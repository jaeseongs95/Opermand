package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;

/**
 * Target-specific secondary termination action used when closing the SSH exec channel or sending a POSIX signal is insufficient
 * (for example, terminating a remote Windows process tree spawned inside PowerShell, SSH_PORTAL-D-0091).
 */
public sealed interface RemoteStopPolicy permits RemoteStopPolicy.None, RemoteStopPolicy.ProcessTreeKill {

    /** No secondary process-tree cleanup command is needed on stop. */
    record None() implements RemoteStopPolicy {
    }

    /** Executes a deterministic process-tree cleanup command on a separate SSH exec channel when stopping an execution. */
    record ProcessTreeKill(PreparedCommand cleanupCommand) implements RemoteStopPolicy {

        public ProcessTreeKill {
            Objects.requireNonNull(cleanupCommand, "cleanupCommand");
        }
    }
}
