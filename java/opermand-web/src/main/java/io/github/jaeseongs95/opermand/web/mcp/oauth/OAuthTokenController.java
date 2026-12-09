package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
        String access_token,
        String token_type,
        long expires_in,
        String refresh_token,
        String scope
    ) {
    }

    public record DcrRequest(
        String client_name,
        List<String> redirect_uris,
        String token_endpoint_auth_method
    ) {
    }

    public record DcrResponse(
        String client_id,
        String client_name,
        List<String> redirect_uris,
        String token_endpoint_auth_method,
        long client_id_issued_at
    ) {
    }

    @PostMapping(
        path = "/oauth/token",
        consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Object> token(
        HttpServletRequest request,
        @RequestParam(name = "grant_type", required = false) String grantType,
        @RequestParam(name = "code", required = false) String code,
        @RequestParam(name = "redirect_uri", required = false) String redirectUri,
        @RequestParam(name = "code_verifier", required = false) String codeVerifier,
        @RequestParam(name = "refresh_token", required = false) String refreshToken,
        @RequestParam(name = "resource", required = false) String resource,
        @RequestParam(name = "client_id", required = false) String formClientId,
        @RequestParam(name = "client_secret", required = false) String formClientSecret
    ) {
        SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped("oauth-token");
        long retryAfter = oauthTokenThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter > 0) {
            return ResponseEntity.status(429)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                .cacheControl(CacheControl.noStore())
                .body(new OAuthErrorBody(OAuthProtocolError.TEMPORARILY_UNAVAILABLE.wire()));
        }

        ClientCreds creds = extractClientCreds(request, formClientId, formClientSecret);
        if (creds == null) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return errorResponse(OAuthProtocolError.INVALID_CLIENT);
        }

        TokenExchangeResult result = tokenService.exchangeToken(new TokenRequest(
            grantType, code, redirectUri, codeVerifier, refreshToken, resource,
            creds.clientId(), creds.clientSecret(), creds.authMethod()
        ));
        if (result instanceof TokenExchangeResult.Issued issued) {
            oauthTokenThrottle.recordSuccess(throttleKey);
            return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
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
        @RequestParam(name = "token", required = false) String token,
        @RequestParam(name = "client_id", required = false) String formClientId,
        @RequestParam(name = "client_secret", required = false) String formClientSecret
    ) {
        SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped("oauth-token");
        long retryAfter = oauthTokenThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter > 0) {
            return ResponseEntity.status(429)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                .cacheControl(CacheControl.noStore())
                .body(new OAuthErrorBody(OAuthProtocolError.TEMPORARILY_UNAVAILABLE.wire()));
        }

        ClientCreds creds = extractClientCreds(request, formClientId, formClientSecret);
        if (creds == null) {
            oauthTokenThrottle.recordFailure(throttleKey);
            return errorResponse(OAuthProtocolError.INVALID_CLIENT);
        }
        boolean ok = tokenService.revokeToken(token, creds.clientId(), creds.clientSecret(), creds.authMethod());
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
        SourceAddressKey dcrKey = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped("oauth-dcr");
        long retryAfter = dcrRateLimiter.tryAcquire(dcrKey);
        if (retryAfter > 0) {
            return ResponseEntity.status(429)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                .cacheControl(CacheControl.noStore())
                .body(new OAuthErrorBody(OAuthProtocolError.TEMPORARILY_UNAVAILABLE.wire()));
        }
        if (body == null) {
            return errorResponse(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        DcrResult result = tokenService.registerDcrClient(body.client_name(), body.redirect_uris(), body.token_endpoint_auth_method());
        if (result instanceof DcrResult.Registered reg) {
            return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(new DcrResponse(
                    reg.clientId(), reg.clientName(), reg.redirectUris(),
                    reg.tokenEndpointAuthMethod(), reg.clientIdIssuedAt()
                ));
        }
        DcrResult.Rejected rejected = (DcrResult.Rejected) result;
        return errorResponse(rejected.error());
    }

    private static ResponseEntity<Object> errorResponse(OAuthProtocolError error) {
        return ResponseEntity.status(error.httpStatus())
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.PRAGMA, "no-cache")
            .body(new OAuthErrorBody(error.wire()));
    }

    private record ClientCreds(String clientId, String clientSecret, OAuthClientAuthMethod authMethod) {
    }

    private static ClientCreds extractClientCreds(HttpServletRequest request, String formClientId, String formClientSecret) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        boolean hasBasic = authHeader != null && authHeader.regionMatches(true, 0, "Basic ", 0, 6);
        boolean hasFormSecret = formClientSecret != null && !formClientSecret.isBlank();
        if (hasBasic && hasFormSecret) {
            return null; // RFC 6749 §2.3: must not use more than one authentication method.
        }
        if (hasBasic) {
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
        if (hasFormSecret) {
            return new ClientCreds(formClientId, formClientSecret, OAuthClientAuthMethod.CLIENT_SECRET_POST);
        }
        return new ClientCreds(formClientId, null, OAuthClientAuthMethod.NONE);
    }
}
