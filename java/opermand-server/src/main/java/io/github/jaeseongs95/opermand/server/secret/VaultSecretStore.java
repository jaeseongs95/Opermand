package io.github.jaeseongs95.opermand.server.secret;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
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
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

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
    private static final JsonFactory JSON = JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private final String vaultUrl;
    private final String mount;
    private final String tokenRef;
    private final LocalFileSecretStore tokenStore;
    private final RestClient restClient;
    private final HttpClient ownedHttpClient;
    private final boolean allowLoopbackHttp;

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        this(vaultUrl, mount, tokenRef, tokenStore, null, false);
    }

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore, RestClient.Builder restClientBuilder) {
        this(vaultUrl, mount, tokenRef, tokenStore, Objects.requireNonNull(restClientBuilder, "restClientBuilder"), false);
    }

    private VaultSecretStore(
        String vaultUrl,
        String mount,
        String tokenRef,
        LocalFileSecretStore tokenStore,
        RestClient.Builder restClientBuilder,
        boolean allowLoopbackHttp
    ) {
        this.vaultUrl = vaultUrl != null ? vaultUrl.trim() : "";
        this.mount = (mount == null || mount.isBlank()) ? "secret" : trimSlashes(mount.trim());
        this.tokenRef = tokenRef != null ? tokenRef.trim() : "";
        this.tokenStore = Objects.requireNonNull(tokenStore, "tokenStore");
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

    static VaultSecretStore forLoopbackHttpTest(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        return new VaultSecretStore(vaultUrl, mount, tokenRef, tokenStore, null, true);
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
                        if (bytes.length > MAX_RESPONSE_BYTES) {
                            throw new SecretResolutionException(reference,
                                "Vault response exceeds maximum allowed size (" + MAX_RESPONSE_BYTES + " bytes)");
                        }
                        return new String(bytes, StandardCharsets.UTF_8);
                    }
                });
        } catch (SecretResolutionException ex) {
            throw ex;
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

    private static SecretValue extractSecretValue(SecretReference reference, String responseBody) {
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), responseBody)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new SecretResolutionException(reference, "Vault response is not a JSON object");
            }
            Map<String, String> entries = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                    throw new SecretResolutionException(reference, "Vault response is not valid JSON");
                }
                String field = parser.currentName();
                JsonToken valToken = parser.nextToken();
                if ("data".equals(field) && valToken == JsonToken.START_OBJECT) {
                    entries = readOuterData(parser, reference);
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) {
                throw new SecretResolutionException(reference, "Vault response is not valid JSON");
            }
            if (entries == null || entries.isEmpty()) {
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
        } catch (SecretResolutionException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw new SecretResolutionException(reference, "Vault response is not valid JSON");
        }
    }

    private static Map<String, String> readOuterData(JsonParser parser, SecretReference reference) {
        Map<String, String> entries = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                throw new SecretResolutionException(reference, "Vault response is not valid JSON");
            }
            String field = parser.currentName();
            JsonToken valToken = parser.nextToken();
            if ("data".equals(field) && valToken == JsonToken.START_OBJECT) {
                entries = readInnerDataStrings(parser, reference);
            } else {
                parser.skipChildren();
            }
        }
        return entries;
    }

    private static Map<String, String> readInnerDataStrings(JsonParser parser, SecretReference reference) {
        Map<String, String> entries = new LinkedHashMap<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                throw new SecretResolutionException(reference, "Vault response is not valid JSON");
            }
            String key = parser.currentName();
            JsonToken valToken = parser.nextToken();
            if (valToken == JsonToken.VALUE_STRING) {
                entries.put(key, parser.getString());
            } else {
                parser.skipChildren();
            }
        }
        return entries;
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
            return InetAddress.getByName(unwrapped).isLoopbackAddress();
        } catch (UnknownHostException ex) {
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
