package io.github.jaeseongs95.opermand.app.session;

import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One single-use opaque session token record storing only the SHA-256 hash and optional rotation timestamp.
 * Rotated rows remain stored until family pruning so token reuse attempts can be detected and trigger family revocation.
 */
public record AdminSessionToken(
    String tokenHash,
    String familyId,
    Instant issuedAt,
    Instant rotatedAt
) {

    private static final Pattern SHA256_HEX = Pattern.compile("[a-f0-9]{64}");

    public AdminSessionToken {
        if (tokenHash == null || !SHA256_HEX.matcher(tokenHash).matches()) {
            throw new IllegalArgumentException("tokenHash must be 64 lowercase hex chars");
        }
        if (familyId == null || familyId.isBlank() || familyId.length() > 36) {
            throw new IllegalArgumentException("familyId must be 1..36 chars");
        }
        Objects.requireNonNull(issuedAt, "issuedAt");
    }

    public AdminSessionToken withRotatedAt(Instant nextRotatedAt) {
        return new AdminSessionToken(tokenHash, familyId, issuedAt, nextRotatedAt);
    }
}
