package io.github.jaeseongs95.opermand.domain.id;

import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An SHA-256 digest as 64 lowercase hex characters (2.x validation.mjs:5, public-contract.mjs:8). A digest is computed by a {@link Digester}; this type only
 * guarantees the shape.
 */
public record Digest(String hex) {

    public static final String SHA256_PREFIX = "sha256:";
    private static final Pattern SHAPE = Pattern.compile("[a-f0-9]{64}");
    private static final int RAW_LENGTH = 32;

    public Digest {
        Objects.requireNonNull(hex, "hex");
        if (!SHAPE.matcher(hex).matches()) {
            throw new IllegalArgumentException("A digest is 64 lowercase hex characters");
        }
    }

    /** Formats this digest with the canonical {@value #SHA256_PREFIX} algorithm prefix. */
    public String prefixed() {
        return SHA256_PREFIX + hex;
    }

    /** Parses a {@code sha256:<64-hex>} label into a {@link Digest}. */
    public static Digest parsePrefixed(String label) {
        Objects.requireNonNull(label, "label");
        if (!label.startsWith(SHA256_PREFIX)) {
            throw new IllegalArgumentException("A digest label must start with " + SHA256_PREFIX);
        }
        return new Digest(label.substring(SHA256_PREFIX.length()));
    }

    /** The digest of the 32 raw bytes an SHA-256 computation returns. */
    public static Digest of(byte[] raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.length != RAW_LENGTH) {
            throw new IllegalArgumentException("A SHA-256 digest is 32 bytes");
        }
        return new Digest(HexFormat.of().formatHex(raw));
    }
}
