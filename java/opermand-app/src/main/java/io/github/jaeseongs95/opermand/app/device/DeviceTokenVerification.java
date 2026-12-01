package io.github.jaeseongs95.opermand.app.device;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;

/**
 * Sealed outcome of verifying a presented Bearer string as a {@code pdt1.<id>.<secret>} device token (stage 4 design B-2, S4-DT-04..07).
 */
public sealed interface DeviceTokenVerification permits
    DeviceTokenVerification.Valid,
    DeviceTokenVerification.Revoked,
    DeviceTokenVerification.InvalidFormat,
    DeviceTokenVerification.NotFound,
    DeviceTokenVerification.SecretMismatch {

    record Valid(DeviceTokenId id, String name) implements DeviceTokenVerification {
        public Valid {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record Revoked(DeviceTokenId id) implements DeviceTokenVerification {
        public Revoked {
            Objects.requireNonNull(id, "id");
        }
    }

    record InvalidFormat() implements DeviceTokenVerification {
    }

    record NotFound() implements DeviceTokenVerification {
    }

    record SecretMismatch(DeviceTokenId id) implements DeviceTokenVerification {
        public SecretMismatch {
            Objects.requireNonNull(id, "id");
        }
    }
}
