package io.github.jaeseongs95.opermand.server.secret;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretProvider;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves {@code secret://vault/<name>} references from HashiCorp Vault KV v2 over Spring {@link RestClient}.
 * Authenticates using the token referenced by {@code BRIDGE_VAULT_TOKEN_REF} (resolved via {@link LocalFileSecretStore}) and fails closed on HTTP,
 * transport, or payload errors without fallback or secret leakage.
 */
public class VaultSecretStore implements SecretProvider, AutoCloseable {

    public static final String SCHEME = "vault";
    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);

    private static final Pattern VAULT_MOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    private final String vaultUrl;
    private final String mount;
    private final String tokenRef;
    private final LocalFileSecretStore tokenStore;
    private final RestClient restClient;
    private final HttpClient ownedHttpClient;
    private final JsonMapper jsonMapper;
    private final boolean allowLoopbackHttp;

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        this(vaultUrl, mount, tokenRef, tokenStore, null, null, false);
    }

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore, JsonMapper jsonMapper) {
        this(vaultUrl, mount, tokenRef, tokenStore, null, jsonMapper, false);
    }

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore, RestClient.Builder restClientBuilder) {
        this(vaultUrl, mount, tokenRef, tokenStore, Objects.requireNonNull(restClientBuilder, "restClientBuilder"), null, false);
    }

    private VaultSecretStore(
        String vaultUrl,
        String mount,
        String tokenRef,
        LocalFileSecretStore tokenStore,
        RestClient.Builder restClientBuilder,
        JsonMapper jsonMapper,
        boolean allowLoopbackHttp
    ) {
        this.vaultUrl = vaultUrl != null ? vaultUrl.trim() : "";
        this.mount = (mount == null || mount.isBlank()) ? "secret" : trimSlashes(mount.trim());
        this.tokenRef = tokenRef != null ? tokenRef.trim() : "";
        this.tokenStore = Objects.requireNonNull(tokenStore, "tokenStore");
        this.jsonMapper = strictJsonMapper(jsonMapper);
        this.allowLoopbackHttp = allowLoopbackHttp;
        RestClient.Builder effectiveBuilder;
        if (restClientBuilder == null) {
            this.ownedHttpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
            JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(this.ownedHttpClient);
            requestFactory.setReadTimeout(READ_TIMEOUT);
            effectiveBuilder = RestClient.builder().requestFactory(requestFactory);
        } else {
            this.ownedHttpClient = null;
            effectiveBuilder = restClientBuilder.clone();
        }
        this.restClient = effectiveBuilder.build();
    }

    private static JsonMapper strictJsonMapper(JsonMapper base) {
        JsonMapper.Builder builder = (base != null ? base : JsonMapper.shared()).rebuild();
        return builder
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    }

    static VaultSecretStore forLoopbackHttpTest(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        return new VaultSecretStore(vaultUrl, mount, tokenRef, tokenStore, null, null, true);
    }

    @Override
    @PreDestroy
    public void close() {
        if (ownedHttpClient != null) {
            ownedHttpClient.close();
        }
    }

    @Override
    public String provider() {
        return SCHEME;
    }

    @Override
    public SecretValue resolve(SecretReference reference) {
        Objects.requireNonNull(reference, "reference");
        if (!SCHEME.equals(reference.provider())) {
            throw new SecretResolutionException(reference, "Expected provider '" + SCHEME + "'");
        }
        if (vaultUrl.isEmpty()) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_URL is not configured");
        }
        validateVaultConfig(reference);
        if (tokenRef.isEmpty()) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_TOKEN_REF is not configured");
        }
        SecretReference parsedTokenRef;
        try {
            parsedTokenRef = SecretReference.parse(tokenRef);
        } catch (IllegalArgumentException ex) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_TOKEN_REF is not a valid secret reference", ex);
        }
        if (!LocalFileSecretStore.SCHEME.equals(parsedTokenRef.provider())) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_TOKEN_REF must use the 'file' provider");
        }

        SecretValue tokenValue = tokenStore.resolve(parsedTokenRef);
        char[] tokenChars = tokenValue.reveal();
        String responseBody;
        try {
            String requestUri = trimTrailingSlash(vaultUrl) + "/v1/{mount}/data/{name}";
            responseBody = restClient.get()
                .uri(requestUri, mount, reference.name())
                .header("X-Vault-Token", String.valueOf(tokenChars))
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status >= 300 && status < 400) {
                        throw new SecretResolutionException(reference, "Vault HTTP redirect (" + status + ") is rejected");
                    }
                    if (status >= 400) {
                        throw new SecretResolutionException(reference, "Vault returned HTTP " + status);
                    }
                    try (InputStream bodyStream = response.getBody()) {
                        byte[] bytes = bodyStream.readNBytes(MAX_RESPONSE_BYTES + 1);
                        try {
                            if (bytes.length > MAX_RESPONSE_BYTES) {
                                throw new SecretResolutionException(reference,
                                    "Vault response exceeds maximum allowed size (" + MAX_RESPONSE_BYTES + " bytes)");
                            }
                            return decodeUtf8Strict(bytes, reference);
                        } finally {
                            Arrays.fill(bytes, (byte) 0);
                        }
                    }
                });
        } catch (RestClientResponseException ex) {
            throw new SecretResolutionException(reference, "Vault returned HTTP " + ex.getStatusCode().value());
        } catch (RestClientException ex) {
            throw new SecretResolutionException(reference, "Vault request failed (" + ex.getClass().getSimpleName() + ")", ex);
        } finally {
            Arrays.fill(tokenChars, '\0');
        }

        if (responseBody == null || responseBody.isBlank()) {
            throw new SecretResolutionException(reference, "Vault returned an empty response body");
        }
        return extractSecretValue(reference, responseBody);
    }

    private SecretValue extractSecretValue(SecretReference reference, String responseBody) {
        JsonNode root;
        try {
            root = jsonMapper.readTree(responseBody);
        } catch (JacksonException ex) {
            throw new SecretResolutionException(reference, "Vault response is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new SecretResolutionException(reference, "Vault response is not a JSON object");
        }
        JsonNode outerData = root.get("data");
        JsonNode innerData = (outerData != null && outerData.isObject()) ? outerData.get("data") : null;
        if (innerData == null || !innerData.isObject()) {
            throw new SecretResolutionException(reference, "Vault KV v2 response contains no secret data");
        }
        Map<String, String> entries = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : innerData.properties()) {
            if (entry.getValue().isString()) {
                entries.put(entry.getKey(), entry.getValue().asString());
            }
        }
        if (entries.isEmpty()) {
            throw new SecretResolutionException(reference, "Vault KV v2 response contains no secret data");
        }
        String candidate = entries.get("value");
        if (candidate == null) {
            candidate = entries.get(reference.name());
        }
        if (candidate == null && entries.size() == 1) {
            candidate = entries.values().iterator().next();
        }
        if (candidate == null || candidate.isEmpty()) {
            throw new SecretResolutionException(reference, "Vault KV v2 response did not contain a non-empty secret value");
        }
        return SecretValue.of(candidate);
    }

    private static String decodeUtf8Strict(byte[] bytes, SecretReference reference) {
        CharBuffer decoded = null;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new SecretResolutionException(reference, "Vault response is not valid UTF-8", ex);
        } finally {
            if (decoded != null && decoded.hasArray()) {
                Arrays.fill(decoded.array(), '\0');
            }
        }
    }

    private static String trimTrailingSlash(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private void validateVaultConfig(SecretReference reference) {
        if (!VAULT_MOUNT_PATTERN.matcher(mount).matches()) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_MOUNT must be a single flat mount segment");
        }
        URI uri;
        try {
            uri = URI.create(vaultUrl);
        } catch (IllegalArgumentException ex) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_URL must use https://", ex);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_URL must use https://");
        }
        boolean https = "https".equalsIgnoreCase(scheme);
        boolean testLoopbackHttp = allowLoopbackHttp && "http".equalsIgnoreCase(scheme) && isLoopbackHost(host);
        if (!https && !testLoopbackHttp) {
            throw new SecretResolutionException(reference, "BRIDGE_VAULT_URL must use https://");
        }
    }

    private static boolean isLoopbackHost(String host) {
        String unwrapped = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if ("localhost".equalsIgnoreCase(unwrapped)) {
            return true;
        }
        try {
            return InetAddress.ofLiteral(unwrapped).isLoopbackAddress();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String trimSlashes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '/') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(start, end);
    }
}
