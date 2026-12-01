package io.github.jaeseongs95.opermand.app.device;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;

/**
 * Result of revoking a device token (stage 4 design B-2, S4-DT-05).
 */
public sealed interface DeviceTokenRevocationResult permits
    DeviceTokenRevocationResult.Revoked,
    DeviceTokenRevocationResult.NotFound {

    record Revoked(DeviceTokenId id, Instant revokedAt, boolean alreadyRevoked) implements DeviceTokenRevocationResult {
        public Revoked {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(revokedAt, "revokedAt");
        }
    }

    record NotFound(DeviceTokenId id) implements DeviceTokenRevocationResult {
        public NotFound {
            Objects.requireNonNull(id, "id");
        }
    }
}
