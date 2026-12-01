package io.github.jaeseongs95.opermand.domain.device;

import java.time.Instant;
import java.util.Objects;

/**
 * Public projection of a device token returned by {@code GET /api/devices} (stage 4 design B-2, S4-DT-01).
 * Never carries the raw secret or its SHA-256 digest.
 */
public record DeviceTokenSummary(DeviceTokenId id, String name, Instant createdAt, Instant revokedAt) {

    public DeviceTokenSummary {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }
}
