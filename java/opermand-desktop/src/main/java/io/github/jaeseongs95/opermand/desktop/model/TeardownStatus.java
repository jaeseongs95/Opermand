package io.github.jaeseongs95.opermand.desktop.model;

/**
 * Explicit outcome of tearing down owned SSH local forwards and session transport.
 */
public enum TeardownStatus {
    CLEAN,
    PARTIAL,
    FAILED;

    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
