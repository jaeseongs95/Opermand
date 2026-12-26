package io.github.jaeseongs95.opermand.domain.device;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Identifier of a scoped device token: 128 random bits encoded as 22 unpadded base64url characters (stage 4 design B-2).
 */
public record DeviceTokenId(String value) {

    public static final int LENGTH = 22;
    public static final Pattern PATTERN = Pattern.compile("^[A-Za-z0-9_-]{" + LENGTH + "}$");

    public DeviceTokenId {
        Objects.requireNonNull(value, "value");
        if (!PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("DeviceTokenId must be " + LENGTH + " base64url characters");
        }
    }
}
