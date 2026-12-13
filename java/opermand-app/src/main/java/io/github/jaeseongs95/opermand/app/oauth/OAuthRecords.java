package io.github.jaeseongs95.opermand.app.oauth;

import java.time.Instant;
import java.util.List;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;

/** Persistence row models for the OAuth 2.1 repository port. */
public final class OAuthRecords {

    private OAuthRecords() {
    }

    public record SigningKeyRow(
        OAuthKeyId keyId,
        String publicKeyBase64Url,
        OAuthKeyState state,
        Instant createdAt,
        Instant retireRequestedAt,
        Instant retiredAt
    ) {
    }

    public record ClientRow(
        OAuthClientId clientId,
        String secretHash,
        String clientName,
        List<String> redirectUris,
        OAuthRegistrationKind registrationKind,
        OAuthClientAuthMethod authMethod,
        Instant createdAt,
        String createdBy,
        Instant revokedAt,
        String revokedBy,
        Instant firstAuthorizedAt
    ) {
        public boolean isRevoked() {
            return revokedAt != null;
        }
    }

    public record AuthCodeRow(
        OAuthAuthCodeId id,
        String handoffHash,
        String codeHash,
        OAuthClientId clientId,
        String ownerId,
        String approvedBy,
        String redirectUri,
        String clientState,
        String codeChallenge,
        String resourceUri,
        String grantedScopes,
        Instant issuedAt,
        Instant handoffExpiresAt,
        Instant handedOffAt,
        Instant expiresAt,
        Instant consumedAt,
        String familyId
    ) {
    }

    public record TokenFamilyRow(
        OAuthFamilyId familyId,
        OAuthClientId clientId,
        String ownerId,
        String resourceUri,
        String grantedScopes,
        String approvedBy,
        Instant createdAt,
        Instant refreshedAt,
        Instant expiresAt,
        Instant revokedAt,
        String revokedBy,
        OAuthRevocationReason revocationReason
    ) {
        public boolean isActiveAt(Instant now) {
            return revokedAt == null && expiresAt.isAfter(now);
        }
    }

    public record RefreshTokenRow(
        String tokenHash,
        OAuthFamilyId familyId,
        Instant issuedAt,
        Instant rotatedAt
    ) {
    }
}
