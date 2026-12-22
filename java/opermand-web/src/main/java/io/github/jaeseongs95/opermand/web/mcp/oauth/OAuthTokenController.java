package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NonNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.DcrResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenExchangeResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenRequest;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * MCP-port OAuth 2.1 protocol endpoints: {@code POST /oauth/token}, {@code POST /oauth/revoke} (RFC 7009),
 * and {@code POST /oauth/register} (RFC 7591 DCR).
 */
@RestController
public final class OAuthTokenController {

    private static final String SCOPE_OAUTH_TOKEN = "oauth-token";
    private static final String SCOPE_OAUTH_DCR = "oauth-dcr";
    private static final String HEADER_NO_CACHE = "no-cache";
    private static final String PARAM_CLIENT_ID = "client_id";
    private static final String PARAM_CLIENT_SECRET = "client_secret";
    private static final int MAX_DCR_BODY_BYTES = 65_536;
    private static final JsonMapper JSON_MAPPER = JsonMapper.shared().rebuild()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private final OAuthTokenService tokenService;
    private final WebSecuritySettings securitySettings;
    private final LoginThrottle oauthTokenThrottle;
    private final OAuthDcrRateLimiter dcrRateLimiter;

    public OAuthTokenController(
        OAuthTokenService tokenService,
        WebSecuritySettings securitySettings,
        LoginThrottle oauthTokenThrottle,
        OAuthDcrRateLimiter dcrRateLimiter
    ) {
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService");
        this.securitySettings = Objects.requireNonNull(securitySettings, "securitySettings");
        this.oauthTokenThrottle = Objects.requireNonNull(oauthTokenThrottle, "oauthTokenThrottle");
        this.dcrRateLimiter = Objects.requireNonNull(dcrRateLimiter, "dcrRateLimiter");
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TokenSuccessResponse(
        @JsonProperty("access_token") String accessToken,
        @JsonProperty("token_type") String tokenType,
        @JsonProperty("expires_in") long expiresIn,
        @JsonProperty("refresh_token") String refreshToken,
        String scope
    ) {
    }

    public record DcrRequest(
        @JsonProperty("client_name") String clientName,
        @JsonProperty("redirect_uris") List<String> redirectUris,
        @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod
    ) {
    }

    public record DcrResponse(
        @JsonProperty("client_id") String clientId,
        @JsonProperty("client_name") String clientName,
        @JsonProperty("redirect_uris") List<String> redirectUris,
        @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod,
        @JsonProperty("client_id_issued_at") long clientIdIssuedAt
    ) {
    }

    @PostMapping(
        path = "/oauth/token",
        consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Object> token(
        HttpServletRequest request,
        @RequestParam(required = false) MultiValueMap<@NonNull String, @NonNull String> form
    ) {
        AuthenticatedClient auth = authenticateThrottledClient(request, form);
        if (auth.error() != null) {
            return auth.error();
        }
        SourceAddressKey throttleKey = auth.throttleKey();
        ClientCreds creds = auth.creds();

        TokenExchangeResult result = tokenService.exchangeToken(new TokenRequest(
            firstParam(form, "grant_type"),
            firstParam(form, "code"),
            firstParam(form, "redirect_uri"),
            firstParam(form, "code_verifier"),
            firstParam(form, "refresh_token"),
            firstParam(form, "resource"),
            creds.clientId(),
            creds.clientSecret(),
            creds.authMethod()
        ));
        if (result instanceof TokenExchangeResult.Issued(
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            String refreshToken,
            String scope
        )) {
            oauthTokenThrottle.recordSuccess(throttleKey);
            return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
                .body(new TokenSuccessResponse(accessToken, tokenType, expiresInSeconds, refreshToken, scope));
        }
        TokenExchangeResult.Rejected rejected = (TokenExchangeResult.Rejected) result;
        oauthTokenThrottle.recordFailure(throttleKey);
        return errorResponse(rejected.error());
    }

    @PostMapping(
        path = "/oauth/revoke",
        consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Object> revoke(
        HttpServletRequest request,
        @RequestParam(required = false) MultiValueMap<@NonNull String, @NonNull String> form
    ) {
        AuthenticatedClient auth = authenticateThrottledClient(request, form);
        if (auth.error() != null) {
            return auth.error();
        }
        SourceAddressKey throttleKey = auth.throttleKey();
        ClientCreds creds = auth.creds();
        boolean ok = tokenService.revokeToken(firstParam(form, "token"), creds.clientId(), creds.clientSecret(), creds.authMethod());
        if (!ok) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return errorResponse(OAuthProtocolError.INVALID_CLIENT);
        }
        oauthTokenThrottle.recordSuccess(throttleKey);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
            .build();
    }

    private AuthenticatedClient authenticateThrottledClient(HttpServletRequest request, MultiValueMap<String, String> form) {
        SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped(SCOPE_OAUTH_TOKEN);
        long retryAfter = oauthTokenThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter > 0) {
            return new AuthenticatedClient(throttleKey, null, rateLimitedResponse(retryAfter));
        }
        if (hasQueryString(request) || hasDuplicateParam(form)) {
            return new AuthenticatedClient(throttleKey, null, errorResponse(OAuthProtocolError.INVALID_REQUEST));
        }
        ClientCreds creds = extractClientCreds(request, firstParam(form, PARAM_CLIENT_ID), firstParam(form, PARAM_CLIENT_SECRET)).orElse(null);
        if (creds == null) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return new AuthenticatedClient(throttleKey, null, errorResponse(OAuthProtocolError.INVALID_CLIENT));
        }
        return new AuthenticatedClient(throttleKey, creds, null);
    }

    @PostMapping(
        path = "/oauth/register",
        consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Object> register(HttpServletRequest request) {
        SourceAddressKey dcrKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped(SCOPE_OAUTH_DCR);
        long retryAfter = dcrRateLimiter.tryAcquire(dcrKey);
        if (retryAfter > 0) {
            return rateLimitedResponse(retryAfter);
        }
        if (hasQueryString(request)) {
            return errorResponse(OAuthProtocolError.INVALID_REQUEST);
        }
        DcrRequest body = parseDcrRequest(request).orElse(null);
        if (body == null) {
            return errorResponse(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        DcrResult result = tokenService.registerDcrClient(body.clientName(), body.redirectUris(), body.tokenEndpointAuthMethod());
        if (result instanceof DcrResult.Registered(
            String clientId,
            String clientName,
            List<String> redirectUris,
            String tokenEndpointAuthMethod,
            long clientIdIssuedAt
        )) {
            return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
                .body(new DcrResponse(clientId, clientName, redirectUris, tokenEndpointAuthMethod, clientIdIssuedAt));
        }
        DcrResult.Rejected rejected = (DcrResult.Rejected) result;
        return errorResponse(rejected.error(), rejected.errorDescription());
    }

    private static boolean hasQueryString(HttpServletRequest request) {
        String rawQuery = request.getQueryString();
        return rawQuery != null && !rawQuery.isEmpty();
    }

    private static Optional<DcrRequest> parseDcrRequest(HttpServletRequest request) {
        byte[] raw = readBoundedDcrBody(request).orElse(null);
        if (raw == null || raw.length == 0) {
            return Optional.empty();
        }
        String text = decodeStrictUtf8(raw).orElse(null);
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        JsonNode root;
        try {
            root = JSON_MAPPER.readTree(text);
        } catch (JacksonException ex) {
            return Optional.empty();
        }
        if (root == null || !root.isObject()) {
            return Optional.empty();
        }
        ParsedField<String> clientName = readOptionalJsonString(root, "client_name");
        if (!clientName.valid()) {
            return Optional.empty();
        }
        ParsedField<String> authMethod = readOptionalJsonString(root, "token_endpoint_auth_method");
        if (!authMethod.valid()) {
            return Optional.empty();
        }
        ParsedField<List<String>> redirectUris = readOptionalRedirectUris(root);
        if (!redirectUris.valid()) {
            return Optional.empty();
        }
        return Optional.of(new DcrRequest(clientName.value(), redirectUris.value(), authMethod.value()));
    }

    private record ParsedField<T>(boolean valid, T value) {
        static <T> ParsedField<T> ok(T value) {
            return new ParsedField<>(true, value);
        }

        static <T> ParsedField<T> invalid() {
            return new ParsedField<>(false, null);
        }
    }

    private static ParsedField<String> readOptionalJsonString(JsonNode root, String field) {
        if (!root.has(field)) {
            return ParsedField.ok(null);
        }
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return ParsedField.ok(null);
        }
        if (!node.isString()) {
            return ParsedField.invalid();
        }
        return ParsedField.ok(node.asString());
    }

    private static ParsedField<List<String>> readOptionalRedirectUris(JsonNode root) {
        if (!root.has("redirect_uris")) {
            return ParsedField.ok(null);
        }
        JsonNode node = root.get("redirect_uris");
        if (node == null || node.isNull()) {
            return ParsedField.ok(null);
        }
        if (!node.isArray()) {
            return ParsedField.invalid();
        }
        List<String> out = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isString()) {
                return ParsedField.invalid();
            }
            out.add(item.asString());
        }
        return ParsedField.ok(out);
    }

    private static Optional<byte[]> readBoundedDcrBody(HttpServletRequest request) {
        long contentLength = request.getContentLengthLong();
        if (contentLength > MAX_DCR_BODY_BYTES) {
            return Optional.empty();
        }
        try (InputStream in = request.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(MAX_DCR_BODY_BYTES, 4096));
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_DCR_BODY_BYTES) {
                    return Optional.empty();
                }
                out.write(buf, 0, read);
            }
            return Optional.of(out.toByteArray());
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private static Optional<String> decodeStrictUtf8(byte[] bytes) {
        try {
            return Optional.of(AdminRequestPolicy.decodeUtf8Strict(bytes));
        } catch (CharacterCodingException ex) {
            return Optional.empty();
        }
    }

    private static ResponseEntity<Object> rateLimitedResponse(long retryAfter) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
            .body(new OAuthErrorBody(OAuthProtocolError.TEMPORARILY_UNAVAILABLE.wire()));
    }

    private static ResponseEntity<Object> errorResponse(OAuthProtocolError error) {
        return errorResponse(error, null);
    }

    private static ResponseEntity<Object> errorResponse(OAuthProtocolError error, String errorDescription) {
        return ResponseEntity.status(error.httpStatus())
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
            .body(new OAuthErrorBody(error.wire(), errorDescription));
    }

    private static boolean hasDuplicateParam(MultiValueMap<String, String> form) {
        if (form == null || form.isEmpty()) {
            return false;
        }
        for (List<String> values : form.values()) {
            if (values.size() > 1) {
                return true;
            }
        }
        return false;
    }

    private static String firstParam(MultiValueMap<String, String> form, String name) {
        return form == null ? null : form.getFirst(name);
    }

    private record AuthenticatedClient(SourceAddressKey throttleKey, ClientCreds creds, ResponseEntity<Object> error) {
    }

    private record ClientCreds(String clientId, String clientSecret, OAuthClientAuthMethod authMethod) {
    }

    private static Optional<ClientCreds> extractClientCreds(HttpServletRequest request, String formClientId, String formClientSecret) {
        String authHeader = switch (AdminRequestPolicy.readHeaderValue(request, HttpHeaders.AUTHORIZATION)) {
            case AdminRequestPolicy.HeaderValue.Duplicate ignored -> null;
            case AdminRequestPolicy.HeaderValue.Absent ignored -> "";
            case AdminRequestPolicy.HeaderValue.Single(String value) -> value;
        };
        if (authHeader == null) {
            return Optional.empty();
        }
        if (!authHeader.isEmpty() && Utf8Text.hasInvalidOrHiddenCharacters(authHeader)) {
            return Optional.empty();
        }
        boolean hasBasic = authHeader.regionMatches(true, 0, "Basic ", 0, 6);
        if (!authHeader.isEmpty() && !hasBasic) {
            return Optional.empty();
        }
        boolean hasFormSecret = formClientSecret != null && !formClientSecret.isBlank();
        if (hasBasic && formClientSecret != null) {
            return Optional.empty();
        }
        if (hasBasic) {
            return parseBasicAuth(authHeader, formClientId);
        }
        if (hasFormSecret) {
            return Optional.of(new ClientCreds(formClientId, formClientSecret, OAuthClientAuthMethod.CLIENT_SECRET_POST));
        }
        return Optional.of(new ClientCreds(formClientId, null, OAuthClientAuthMethod.NONE));
    }

    private static Optional<ClientCreds> parseBasicAuth(String authHeader, String formClientId) {
        String encoded = authHeader.substring(6);
        if (encoded.isEmpty() || AdminRequestPolicy.containsWhitespace(encoded)) {
            return Optional.empty();
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            if (!Base64.getEncoder().encodeToString(decoded).equals(encoded)) {
                return Optional.empty();
            }
            String pair = decodeStrictUtf8(decoded).orElse(null);
            if (pair == null) {
                return Optional.empty();
            }
            int sep = pair.indexOf(':');
            if (sep <= 0) {
                return Optional.empty();
            }
            String basicId = pair.substring(0, sep);
            String basicSecret = pair.substring(sep + 1);
            if (formClientId != null && !formClientId.isBlank() && !formClientId.equals(basicId)) {
                return Optional.empty();
            }
            return Optional.of(new ClientCreds(basicId, basicSecret, OAuthClientAuthMethod.CLIENT_SECRET_BASIC));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
