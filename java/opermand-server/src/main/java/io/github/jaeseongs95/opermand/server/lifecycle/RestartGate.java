package io.github.jaeseongs95.opermand.server.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Evaluates all registered {@link RestartBlocker}s before allowing a supervised restart (stage 4 design A.10, S4-RS-02).
 */
public class RestartGate {

    private final List<RestartBlocker> blockers;

    public RestartGate(List<RestartBlocker> blockers) {
        this.blockers = List.copyOf(Objects.requireNonNull(blockers, "blockers"));
    }

    /** Returns the names of all blockers currently reporting busy; empty when the server is idle. */
    public List<String> activeBlockers() {
        List<String> busy = new ArrayList<>();
        for (RestartBlocker blocker : blockers) {
            if (blocker.isBusy()) {
                busy.add(blocker.blockerName());
            }
        }
        return List.copyOf(busy);
    }

    /** Returns {@code true} when no blocker is busy. */
    public boolean isIdle() {
        return activeBlockers().isEmpty();
    }
}
