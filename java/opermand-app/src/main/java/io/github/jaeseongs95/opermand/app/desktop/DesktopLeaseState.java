package io.github.jaeseongs95.opermand.app.desktop;

/** Lifecycle state of a persisted {@link DesktopLeaseRecord}; closed/expired leases never reopen (stage 4 design B-13). */
public enum DesktopLeaseState {
    OPEN,
    CLOSED,
    EXPIRED;

    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
