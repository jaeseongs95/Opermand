package io.github.jaeseongs95.opermand.server.secret;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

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
import tools.jackson.core.json.JsonFactory;

/**
 * Resolves {@code secret://vault/<name>} references from HashiCorp Vault KV v2 over Spring {@link RestClient} (stage 4 design A.2, S4-RK-05).
 * Authenticates using the token referenced by {@code BRIDGE_VAULT_TOKEN_REF} (resolved via {@link LocalFileSecretStore}) and fails closed on HTTP,
 * transport, or payload errors without fallback or secret leakage.
 */
public class VaultSecretStore implements SecretProvider {

    public static final String SCHEME = "vault";

    private static final Pattern VAULT_MOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final JsonFactory JSON = new JsonFactory();

    private final String vaultUrl;
    private final String mount;
    private final String tokenRef;
    private final LocalFileSecretStore tokenStore;
    private final RestClient.Builder restClientBuilder;
    private final boolean allowLoopbackHttp;

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        this(vaultUrl, mount, tokenRef, tokenStore, RestClient.builder(), false);
    }

    public VaultSecretStore(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore, RestClient.Builder restClientBuilder) {
        this(vaultUrl, mount, tokenRef, tokenStore, restClientBuilder, false);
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
        this.restClientBuilder = Objects.requireNonNull(restClientBuilder, "restClientBuilder");
        this.allowLoopbackHttp = allowLoopbackHttp;
    }

    static VaultSecretStore forLoopbackHttpTest(String vaultUrl, String mount, String tokenRef, LocalFileSecretStore tokenStore) {
        return new VaultSecretStore(vaultUrl, mount, tokenRef, tokenStore, RestClient.builder(), true);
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
            String baseUrl = trimTrailingSlash(vaultUrl);
            RestClient client = restClientBuilder.clone().baseUrl(baseUrl).build();
            responseBody = client.get()
                .uri("/v1/{mount}/data/{name}", mount, reference.name())
                .header("X-Vault-Token", String.valueOf(tokenChars))
                .retrieve()
                .body(String.class);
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
            Map<String, String> entries = readKvV2Data(parser);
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
        } catch (JacksonException ex) {
            throw new SecretResolutionException(reference, "Vault response is not valid JSON");
        }
    }

    private static Map<String, String> readKvV2Data(JsonParser parser) {
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            if ("data".equals(field) && token == JsonToken.START_OBJECT) {
                return readOuterDataObject(parser);
            }
            parser.skipChildren();
        }
        return null;
    }

    private static Map<String, String> readOuterDataObject(JsonParser parser) {
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            if ("data".equals(field) && token == JsonToken.START_OBJECT) {
                Map<String, String> values = new LinkedHashMap<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String key = parser.currentName();
                    JsonToken valToken = parser.nextToken();
                    if (valToken == JsonToken.VALUE_STRING) {
                        values.put(key, parser.getString());
                    } else {
                        parser.skipChildren();
                    }
                }
                return values;
            }
            parser.skipChildren();
        }
        return null;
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
