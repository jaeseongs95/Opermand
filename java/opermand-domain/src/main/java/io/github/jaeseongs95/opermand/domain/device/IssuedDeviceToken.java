package io.github.jaeseongs95.opermand.domain.device;

import java.time.Instant;
import java.util.Objects;

/**
 * Result of issuing a new device token.
 * {@link #token()} holds the full {@code pdt1.<id>.<secret>} string once for the creation response and is redacted from {@link #toString()}.
 */
public record IssuedDeviceToken(DeviceTokenId id, String name, Instant createdAt, String token) {

    public IssuedDeviceToken {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(token, "token");
        if (!token.startsWith("pdt1." + id.value() + ".")) {
            throw new IllegalArgumentException("Issued token must match pdt1.<id>.<secret>");
        }
    }

    @Override
    public String toString() {
        return "IssuedDeviceToken[id=" + id.value() + ", name=" + name + ", createdAt=" + createdAt + ", token=[redacted]]";
    }
}
