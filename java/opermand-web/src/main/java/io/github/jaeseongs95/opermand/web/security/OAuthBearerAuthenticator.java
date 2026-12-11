package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.VerifyResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;

/**
 * Verifies OAuth 2.1 Ed25519 JWT Bearer access tokens on {@code /mcp} in strict order:
 * (1) EdDSA signature + header + claims, (2) {@code mcp:tools} scope check, (3) short read-only PK lookup on {@code oauth_token_family}.
 */
public final class OAuthBearerAuthenticator {

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.KeyRingHolder keyRingHolder;
    private final OAuthAccessTokenCodec tokenCodec;
    private final OAuthTokenService tokenService;
    private final OAuthUriPolicy uriPolicy;
    private final Clock clock;

    public OAuthBearerAuthenticator(
        OAuthServerSettings settings,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthAccessTokenCodec tokenCodec,
        OAuthTokenService tokenService,
        OAuthUriPolicy uriPolicy,
        Clock clock
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.keyRingHolder = Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        this.tokenCodec = Objects.requireNonNull(tokenCodec, "tokenCodec");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService");
        this.uriPolicy = Objects.requireNonNull(uriPolicy, "uriPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public sealed interface AuthResult permits AuthResult.Authenticated, AuthResult.ExpiredValidSignature, AuthResult.InsufficientScope, AuthResult.Invalid {
        record Authenticated(OwnerId ownerId) implements AuthResult {
        }

        record ExpiredValidSignature() implements AuthResult {
        }

        record InsufficientScope() implements AuthResult {
        }

        record Invalid() implements AuthResult {
        }
    }

    public AuthResult authenticate(String presentedBearer) {
        if (!settings.mcpOAuthEnabled() || presentedBearer == null || presentedBearer.isBlank() || !presentedBearer.contains(".")) {
            return new AuthResult.Invalid();
        }
        String expectedIssuer = uriPolicy.originOf(settings.publicUrl());
        String expectedAudience = uriPolicy.normalizeResourceUrl(settings.publicUrl());
        VerifyResult verified = tokenCodec.verify(
            presentedBearer, keyRingHolder.current(), expectedIssuer, expectedAudience, clock.instant(), true
        );
        return switch (verified) {
            case VerifyResult.ExpiredValidSignature ignored -> new AuthResult.ExpiredValidSignature();
            case VerifyResult.InsufficientScope ignored -> new AuthResult.InsufficientScope();
            case VerifyResult.Invalid ignored -> new AuthResult.Invalid();
            case VerifyResult.Valid valid -> {
                if (!tokenService.isTokenFamilyActive(valid.claims().familyId())) {
                    yield new AuthResult.Invalid();
                }
                yield new AuthResult.Authenticated(valid.claims().ownerId());
            }
        };
    }

    public String resourceMetadataUrl() {
        return uriPolicy.originOf(settings.publicUrl()) + "/.well-known/oauth-protected-resource";
    }
}
