package io.github.jaeseongs95.opermand.app.session;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Persistent administrator browser session family holding client fingerprint, strict absolute expiration,
 * step-up {@code authTime}, bound CSRF token, and explicit revocation state.
 */
public record AdminSessionFamily(
    String familyId,
    String principalSubject,
    String authMode,
    String configFingerprint,
    String csrfToken,
    String clientFamily,
    String clientHash,
    Instant createdAt,
    Instant lastSeenAt,
    Instant authTime,
    Instant expiresAt,
    Instant revokedAt,
    String revocationReason
) {

    private static final Pattern SHA256_HEX = Pattern.compile("[a-f0-9]{64}");

    public AdminSessionFamily {
        if (familyId == null || familyId.isBlank() || familyId.length() > 36) {
            throw new IllegalArgumentException("familyId must be 1..36 chars");
        }
        Objects.requireNonNull(principalSubject, "principalSubject");
        if (AdminAuthMode.fromWireValue(authMode).isEmpty()) {
            throw new IllegalArgumentException(
                "authMode must be '" + AdminAuthMode.TOKEN.wire() + "' or '" + AdminAuthMode.OIDC.wire() + "'"
            );
        }
        if (configFingerprint == null || !SHA256_HEX.matcher(configFingerprint).matches()) {
            throw new IllegalArgumentException("configFingerprint must be 64 lowercase hex chars");
        }
        if (csrfToken == null || !SHA256_HEX.matcher(csrfToken).matches()) {
            throw new IllegalArgumentException("csrfToken must be 64 lowercase hex chars");
        }
        Objects.requireNonNull(clientFamily, "clientFamily");
        if (clientHash == null || !SHA256_HEX.matcher(clientHash).matches()) {
            throw new IllegalArgumentException("clientHash must be 64 lowercase hex chars");
        }
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        Objects.requireNonNull(authTime, "authTime");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public String shortId() {
        return familyId.length() >= 8 ? familyId.substring(0, 8) : familyId;
    }

    public Instant effectiveExpiresAt(int currentPolicyTtlMinutes) {
        Instant policyCap = createdAt.plusSeconds(currentPolicyTtlMinutes * 60L);
        return expiresAt.isBefore(policyCap) ? expiresAt : policyCap;
    }

    public AdminSessionFamily withLastSeenAt(Instant nextLastSeenAt) {
        return new AdminSessionFamily(
            familyId, principalSubject, authMode, configFingerprint, csrfToken,
            clientFamily, clientHash, createdAt, nextLastSeenAt, authTime, expiresAt, revokedAt, revocationReason
        );
    }

    public AdminSessionFamily withAuthTime(Instant nextAuthTime, Instant nextLastSeenAt) {
        return new AdminSessionFamily(
            familyId, principalSubject, authMode, configFingerprint, csrfToken,
            clientFamily, clientHash, createdAt, nextLastSeenAt, nextAuthTime, expiresAt, revokedAt, revocationReason
        );
    }

    public AdminSessionFamily withRevoked(Instant nextRevokedAt, String reason) {
        return new AdminSessionFamily(
            familyId, principalSubject, authMode, configFingerprint, csrfToken,
            clientFamily, clientHash, createdAt, lastSeenAt, authTime, expiresAt, nextRevokedAt, reason
        );
    }
}
