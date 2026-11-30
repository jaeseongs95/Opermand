package io.github.jaeseongs95.opermand.app.desktop;

/** Remote desktop transport backend recorded on a persistent {@link DesktopLeaseRecord} (stage 4 design B-13). */
public enum DesktopLeaseBackend {
    XVNC,
    RDP,
    RFB;

    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
