package io.github.jaeseongs95.opermand.desktop.session;

import java.util.Arrays;
import java.util.Objects;

import org.jspecify.annotations.NonNull;

/**
 * Result of observing a desktop framebuffer, carrying the raw PNG bytes and geometry metadata.
 */
public record ObserveResult(
    DesktopSessionSnapshot session,
    String frameId,
    int width,
    int height,
    long geometryRevision,
    byte[] pngBytes
) {

    public ObserveResult {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(pngBytes, "pngBytes");
        if (pngBytes.length == 0) {
            throw new IllegalArgumentException("pngBytes must not be empty");
        }
        pngBytes = pngBytes.clone();
    }

    @Override
    public byte[] pngBytes() {
        return pngBytes.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ObserveResult that)) {
            return false;
        }
        return width == that.width
            && height == that.height
            && geometryRevision == that.geometryRevision
            && session.equals(that.session)
            && frameId.equals(that.frameId)
            && Arrays.equals(pngBytes, that.pngBytes);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(session, frameId, width, height, geometryRevision);
        return 31 * result + Arrays.hashCode(pngBytes);
    }

    @Override
    public @NonNull String toString() {
        return "ObserveResult[session=" + session
            + ", frameId=" + frameId
            + ", width=" + width
            + ", height=" + height
            + ", geometryRevision=" + geometryRevision
            + ", pngBytes=" + pngBytes.length + "B]";
    }
}
