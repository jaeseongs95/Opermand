package io.github.jaeseongs95.opermand.server.lifecycle;

/** Process supervisor hosting Opermand. */
public enum SupervisorKind {
    NONE,
    SYSTEMD,
    WINDOWS_SERVICE
}
