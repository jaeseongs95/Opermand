package io.github.jaeseongs95.opermand.desktop.model;

import java.util.Arrays;
import java.util.Objects;

import org.jspecify.annotations.NonNull;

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

    @Override
    public boolean equals(Object obj) {
        return obj instanceof DesktopFrame(int otherWidth, int otherHeight, long otherGeometryRevision, byte[] otherPngBytes)
            && width == otherWidth
            && height == otherHeight
            && geometryRevision == otherGeometryRevision
            && Arrays.equals(pngBytes, otherPngBytes);
    }

    @Override
    public int hashCode() {
        int result = Integer.hashCode(width);
        result = 31 * result + Integer.hashCode(height);
        result = 31 * result + Long.hashCode(geometryRevision);
        result = 31 * result + Arrays.hashCode(pngBytes);
        return result;
    }

    @Override
    public @NonNull String toString() {
        return "DesktopFrame[width=" + width
            + ", height=" + height
            + ", geometryRevision=" + geometryRevision
            + ", pngBytes=" + pngBytes.length + " bytes]";
    }
}
