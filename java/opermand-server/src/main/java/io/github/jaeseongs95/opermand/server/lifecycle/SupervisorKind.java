package io.github.jaeseongs95.opermand.server.lifecycle;

/** Process supervisor hosting Opermand (stage 4 design A.10, S4-RS-04, S4-RS-06, S4-RS-08). */
public enum SupervisorKind {
    NONE,
    SYSTEMD,
    WINDOWS_SERVICE
}
