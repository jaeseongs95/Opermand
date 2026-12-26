package io.github.jaeseongs95.opermand.domain.device;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Lowercase 64-hex SHA-256 digest of a device token secret.
 * Comparisons use constant-time {@link MessageDigest#isEqual(byte[], byte[])}.
 */
public record DeviceTokenSecretDigest(String hex) {

    public static final int HEX_LENGTH = 64;
    public static final Pattern PATTERN = Pattern.compile("^[a-f0-9]{" + HEX_LENGTH + "}$");

    public DeviceTokenSecretDigest {
        Objects.requireNonNull(hex, "hex");
        if (!PATTERN.matcher(hex).matches()) {
            throw new IllegalArgumentException("DeviceTokenSecretDigest must be " + HEX_LENGTH + " lowercase hex characters");
        }
    }

    /** Constant-time digest comparison to prevent timing leaks. */
    public boolean matches(DeviceTokenSecretDigest candidate) {
        Objects.requireNonNull(candidate, "candidate");
        return MessageDigest.isEqual(hex.getBytes(StandardCharsets.US_ASCII), candidate.hex.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public String toString() {
        return "DeviceTokenSecretDigest[redacted]";
    }
}
