package io.github.jaeseongs95.opermand.domain.device;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.time.Instant;
import java.util.Objects;

/**
 * Public projection of a device token returned by {@code GET /api/devices}.
 * Never carries the raw secret or its SHA-256 digest.
 */
public record DeviceTokenSummary(DeviceTokenId id, String name, Instant createdAt, Instant revokedAt) {

    public DeviceTokenSummary {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
        if (Utf8Text.hasInvalidOrHiddenCharacters(name)) {
            throw new IllegalArgumentException("Device token name must be 1.." + DeviceToken.MAX_NAME_CHARS + " visible characters");
        }
        String trimmed = new Utf8Text(name).trimmed().value();
        if (trimmed.isEmpty() || trimmed.length() > DeviceToken.MAX_NAME_CHARS) {
            throw new IllegalArgumentException("Device token name must be 1.." + DeviceToken.MAX_NAME_CHARS + " visible characters");
        }
        name = trimmed;
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }
}
