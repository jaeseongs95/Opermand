package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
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
        @RequestParam(required = false) MultiValueMap<String, String> form
    ) {
        SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped(SCOPE_OAUTH_TOKEN);
        long retryAfter = oauthTokenThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter > 0) {
            return rateLimitedResponse(retryAfter);
        }
        if (hasQueryString(request) || hasDuplicateParam(form)) {
            return errorResponse(OAuthProtocolError.INVALID_REQUEST);
        }

        ClientCreds creds = extractClientCreds(request, firstParam(form, PARAM_CLIENT_ID), firstParam(form, PARAM_CLIENT_SECRET));
        if (creds == null) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return errorResponse(OAuthProtocolError.INVALID_CLIENT);
        }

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
        if (result instanceof TokenExchangeResult.Issued issued) {
            oauthTokenThrottle.recordSuccess(throttleKey);
            return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
                .body(new TokenSuccessResponse(
                    issued.accessToken(), issued.tokenType(), issued.expiresInSeconds(),
                    issued.refreshToken(), issued.scope()
                ));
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
        @RequestParam(required = false) MultiValueMap<String, String> form
    ) {
        SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped(SCOPE_OAUTH_TOKEN);
        long retryAfter = oauthTokenThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter > 0) {
            return rateLimitedResponse(retryAfter);
        }
        if (hasQueryString(request) || hasDuplicateParam(form)) {
            return errorResponse(OAuthProtocolError.INVALID_REQUEST);
        }

        ClientCreds creds = extractClientCreds(request, firstParam(form, PARAM_CLIENT_ID), firstParam(form, PARAM_CLIENT_SECRET));
        if (creds == null) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return errorResponse(OAuthProtocolError.INVALID_CLIENT);
        }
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
        DcrRequest body = parseDcrRequest(request);
        if (body == null) {
            return errorResponse(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        DcrResult result = tokenService.registerDcrClient(body.clientName(), body.redirectUris(), body.tokenEndpointAuthMethod());
        if (result instanceof DcrResult.Registered reg) {
            return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, HEADER_NO_CACHE)
                .body(new DcrResponse(
                    reg.clientId(), reg.clientName(), reg.redirectUris(),
                    reg.tokenEndpointAuthMethod(), reg.clientIdIssuedAt()
                ));
        }
        DcrResult.Rejected rejected = (DcrResult.Rejected) result;
        return errorResponse(rejected.error(), rejected.errorDescription());
    }

    private static boolean hasQueryString(HttpServletRequest request) {
        String rawQuery = request.getQueryString();
        return rawQuery != null && !rawQuery.isEmpty();
    }

    private static DcrRequest parseDcrRequest(HttpServletRequest request) {
        byte[] raw = readBoundedBody(request, MAX_DCR_BODY_BYTES);
        if (raw == null || raw.length == 0) {
            return null;
        }
        String text = decodeStrictUtf8(raw);
        if (text == null || text.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = JSON_MAPPER.readTree(text);
        } catch (JacksonException ex) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        ParsedField<String> clientName = readOptionalJsonString(root, "client_name");
        if (!clientName.valid()) {
            return null;
        }
        ParsedField<String> authMethod = readOptionalJsonString(root, "token_endpoint_auth_method");
        if (!authMethod.valid()) {
            return null;
        }
        ParsedField<List<String>> redirectUris = readOptionalJsonStringList(root, "redirect_uris");
        if (!redirectUris.valid()) {
            return null;
        }
        return new DcrRequest(clientName.value(), redirectUris.value(), authMethod.value());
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

    private static ParsedField<List<String>> readOptionalJsonStringList(JsonNode root, String field) {
        if (!root.has(field)) {
            return ParsedField.ok(null);
        }
        JsonNode node = root.get(field);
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

    private static byte[] readBoundedBody(HttpServletRequest request, int maxBytes) {
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBytes) {
            return null;
        }
        try (InputStream in = request.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            return null;
        }
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            return null;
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
            if (values != null && values.size() > 1) {
                return true;
            }
        }
        return false;
    }

    private static String firstParam(MultiValueMap<String, String> form, String name) {
        return form == null ? null : form.getFirst(name);
    }

    private record ClientCreds(String clientId, String clientSecret, OAuthClientAuthMethod authMethod) {
    }

    private static ClientCreds extractClientCreds(HttpServletRequest request, String formClientId, String formClientSecret) {
        String authHeader = switch (AdminRequestPolicy.readHeaderValue(request, HttpHeaders.AUTHORIZATION)) {
            case AdminRequestPolicy.HeaderValue.Duplicate ignored -> null;
            case AdminRequestPolicy.HeaderValue.Absent ignored -> "";
            case AdminRequestPolicy.HeaderValue.Single(String value) -> value;
        };
        if (authHeader == null) {
            return null;
        }
        boolean hasBasic = authHeader.regionMatches(true, 0, "Basic ", 0, 6);
        boolean hasFormSecret = formClientSecret != null && !formClientSecret.isBlank();
        if (hasBasic && hasFormSecret) {
            return null;
        }
        if (hasBasic) {
            return parseBasicAuth(authHeader, formClientId);
        }
        if (hasFormSecret) {
            return new ClientCreds(formClientId, formClientSecret, OAuthClientAuthMethod.CLIENT_SECRET_POST);
        }
        return new ClientCreds(formClientId, null, OAuthClientAuthMethod.NONE);
    }

    private static ClientCreds parseBasicAuth(String authHeader, String formClientId) {
        try {
            byte[] decoded = Base64.getDecoder().decode(authHeader.substring(6).trim());
            String pair = decodeStrictUtf8(decoded);
            if (pair == null) {
                return null;
            }
            int sep = pair.indexOf(':');
            if (sep <= 0) {
                return null;
            }
            String basicId = pair.substring(0, sep);
            String basicSecret = pair.substring(sep + 1);
            if (formClientId != null && !formClientId.isBlank() && !formClientId.equals(basicId)) {
                return null;
            }
            return new ClientCreds(basicId, basicSecret, OAuthClientAuthMethod.CLIENT_SECRET_BASIC);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
