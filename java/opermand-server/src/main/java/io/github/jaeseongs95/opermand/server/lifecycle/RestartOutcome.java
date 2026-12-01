package io.github.jaeseongs95.opermand.server.lifecycle;

import java.util.List;
import java.util.Objects;

/** Sealed outcome of a restart request (stage 4 design A.10). */
public sealed interface RestartOutcome permits RestartOutcome.Accepted, RestartOutcome.Refused {

    /** Restart was accepted and graceful shutdown with {@code exitStatus} was initiated. */
    record Accepted(int exitStatus, RestartReason reason) implements RestartOutcome {
        public Accepted {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** Restart was refused without stopping the process. */
    record Refused(RestartRefusalReason reason, List<String> activeBlockers) implements RestartOutcome {
        public Refused {
            Objects.requireNonNull(reason, "reason");
            activeBlockers = List.copyOf(Objects.requireNonNull(activeBlockers, "activeBlockers"));
        }
    }
}
