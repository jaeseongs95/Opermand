package io.github.jaeseongs95.opermand.app.target;

import io.github.jaeseongs95.opermand.domain.id.TargetId;

/**
 * Queries persistent active work associated with a target server before permitting detachment.
 */
public interface ActiveTargetWorkCheck {

    /** Counts non-terminal operations and open desktop leases referencing {@code targetId}. */
    TargetBusyStatus check(TargetId targetId);

    /** Summary of active workload preventing target detachment. */
    record TargetBusyStatus(long activeOperations, long openDesktopLeases) {

        public boolean busy() {
            return activeOperations > 0L || openDesktopLeases > 0L;
        }
    }
}
