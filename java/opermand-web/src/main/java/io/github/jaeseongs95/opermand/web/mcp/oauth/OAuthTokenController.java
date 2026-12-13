package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.nio.charset.StandardCharsets;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.DcrResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenExchangeResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenRequest;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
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
            .build();
    }

    @PostMapping(
        path = "/oauth/register",
        consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Object> register(HttpServletRequest request, @RequestBody(required = false) DcrRequest body) {
        SourceAddressKey dcrKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped(SCOPE_OAUTH_DCR);
        long retryAfter = dcrRateLimiter.tryAcquire(dcrKey);
        if (retryAfter > 0) {
            return rateLimitedResponse(retryAfter);
        }
        if (body == null) {
            return errorResponse(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        DcrResult result = tokenService.registerDcrClient(body.clientName(), body.redirectUris(), body.tokenEndpointAuthMethod());
        if (result instanceof DcrResult.Registered reg) {
            return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(new DcrResponse(
                    reg.clientId(), reg.clientName(), reg.redirectUris(),
                    reg.tokenEndpointAuthMethod(), reg.clientIdIssuedAt()
                ));
        }
        DcrResult.Rejected rejected = (DcrResult.Rejected) result;
        return errorResponse(rejected.error(), rejected.errorDescription());
    }

    private static ResponseEntity<Object> rateLimitedResponse(long retryAfter) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
            .cacheControl(CacheControl.noStore())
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

    private static String firstParam(MultiValueMap<String, String> form, String name) {
        return form == null ? null : form.getFirst(name);
    }

    private record ClientCreds(String clientId, String clientSecret, OAuthClientAuthMethod authMethod) {
    }

    private static ClientCreds extractClientCreds(HttpServletRequest request, String formClientId, String formClientSecret) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        boolean hasBasic = authHeader != null && authHeader.regionMatches(true, 0, "Basic ", 0, 6);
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
            String pair = new String(decoded, StandardCharsets.UTF_8);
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
