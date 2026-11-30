package io.github.jaeseongs95.opermand.desktop.model;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable snapshot of an observed desktop framebuffer encoded as PNG.
 */
public record DesktopFrame(int width, int height, long geometryRevision, byte[] pngBytes) {

    public DesktopFrame {
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("Frame dimensions must be positive");
        }
        if (geometryRevision < 1L) {
            throw new IllegalArgumentException("geometryRevision must be >= 1");
        }
        Objects.requireNonNull(pngBytes, "pngBytes");
        if (pngBytes.length == 0) {
            throw new IllegalArgumentException("pngBytes must not be empty");
        }
        pngBytes = Arrays.copyOf(pngBytes, pngBytes.length);
    }

    @Override
    public byte[] pngBytes() {
        return Arrays.copyOf(pngBytes, pngBytes.length);
    }
}
