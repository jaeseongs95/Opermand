package io.github.jaeseongs95.opermand.domain.device;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Stored record of a device token together with its append-only revocation state (stage 4 design B-2).
 * Only the SHA-256 digest of the secret is persisted; raw secrets never exist in this value.
 */
public record DeviceToken(
    DeviceTokenId id,
    String name,
    DeviceTokenSecretDigest secretSha256,
    Instant createdAt,
    String createdBy,
    Instant revokedAt,
    String revokedBy
) {

    public static final int MAX_NAME_CHARS = 128;
    public static final int MAX_ACTOR_CHARS = 128;

    public DeviceToken {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(secretSha256, "secretSha256");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(createdBy, "createdBy");
        if (Utf8Text.hasInvalidOrHiddenCharacters(name)) {
            throw new IllegalArgumentException("Device token name must be 1.." + MAX_NAME_CHARS + " visible characters");
        }
        String trimmed = new Utf8Text(name).trimmed().value();
        if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("Device token name must be 1.." + MAX_NAME_CHARS + " visible characters");
        }
        name = trimmed;
        if (createdBy.length() > MAX_ACTOR_CHARS || Utf8Text.hasInvalidOrHiddenCharacters(createdBy) || new Utf8Text(createdBy).isBlank()) {
            throw new IllegalArgumentException("createdBy must be 1.." + MAX_ACTOR_CHARS + " visible characters");
        }
        if ((revokedAt == null) != (revokedBy == null)) {
            throw new IllegalArgumentException("revokedAt and revokedBy must either both be set or both be null");
        }
        if (revokedAt != null) {
            if (revokedAt.isBefore(createdAt)) {
                throw new IllegalArgumentException("revokedAt must not precede createdAt");
            }
            if (revokedBy.length() > MAX_ACTOR_CHARS || Utf8Text.hasInvalidOrHiddenCharacters(revokedBy) || new Utf8Text(revokedBy).isBlank()) {
                throw new IllegalArgumentException("revokedBy must be 1.." + MAX_ACTOR_CHARS + " visible characters");
            }
        }
    }

    /** Whether a revocation row exists for this device token. */
    public boolean isRevoked() {
        return revokedAt != null;
    }

    /** Non-secret view suitable for {@code GET /api/devices}. */
    public DeviceTokenSummary summary() {
        return new DeviceTokenSummary(id, name, createdAt, revokedAt);
    }
}
