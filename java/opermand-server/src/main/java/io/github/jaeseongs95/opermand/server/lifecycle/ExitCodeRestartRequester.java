package io.github.jaeseongs95.opermand.server.lifecycle;

import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Supervisor-based {@link RestartRequester} that closes the process with exit code {@value #RESTART_EXIT_STATUS} so systemd ({@code Restart=on-failure})
 * or Windows Service recovery restarts Opermand cleanly (stage 4 design A.10, S4-RS-01,02,07,08).
 */
public class ExitCodeRestartRequester implements RestartRequester {

    /** Exit code signaling intentional supervised restart (EX_TEMPFAIL; restarted by systemd/procrun). */
    public static final int RESTART_EXIT_STATUS = 75;
    /** Exit code signaling clean stop without automatic restart. */
    public static final int STOP_EXIT_STATUS = 0;
    /** Exit code signaling permanent configuration/startup failure ({@code RestartPreventExitStatus=78}). */
    public static final int CONFIG_ERROR_EXIT_STATUS = 78;

    private static final Logger LOG = LoggerFactory.getLogger(ExitCodeRestartRequester.class);

    private final RestartGate gate;
    private final SupervisorKind supervisor;
    private final ShutdownHandler shutdownHandler;

    public ExitCodeRestartRequester(RestartGate gate, SupervisorKind supervisor, ShutdownHandler shutdownHandler) {
        this.gate = Objects.requireNonNull(gate, "gate");
        this.supervisor = Objects.requireNonNull(supervisor, "supervisor");
        this.shutdownHandler = Objects.requireNonNull(shutdownHandler, "shutdownHandler");
    }

    public SupervisorKind supervisor() {
        return supervisor;
    }

    @Override
    public RestartOutcome requestRestart(RestartReason reason) {
        Objects.requireNonNull(reason, "reason");
        if (supervisor == SupervisorKind.NONE) {
            LOG.warn("Restart refused ({}): no process supervisor detected", reason);
            return new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of());
        }
        List<String> blockers = gate.activeBlockers();
        if (!blockers.isEmpty()) {
            LOG.warn("Restart refused ({}): active blockers {}", reason, blockers);
            return new RestartOutcome.Refused(RestartRefusalReason.BUSY, blockers);
        }
        LOG.info("Initiating supervised restart ({}) via {} with exit code {}", reason, supervisor, RESTART_EXIT_STATUS);
        shutdownHandler.shutdown(RESTART_EXIT_STATUS);
        return new RestartOutcome.Accepted(RESTART_EXIT_STATUS, reason);
    }
}
