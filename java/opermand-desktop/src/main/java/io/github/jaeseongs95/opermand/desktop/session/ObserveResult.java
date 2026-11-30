package io.github.jaeseongs95.opermand.desktop.session;

import java.util.Objects;

/**
 * Result of observing a desktop framebuffer, carrying the Base64-encoded PNG image and geometry metadata.
 */
public record ObserveResult(
    DesktopSessionSnapshot session,
    String frameId,
    int width,
    int height,
    long geometryRevision,
    String pngBase64
) {

    public ObserveResult {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(pngBase64, "pngBase64");
    }
}
