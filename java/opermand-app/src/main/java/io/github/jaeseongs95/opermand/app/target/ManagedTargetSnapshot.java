package io.github.jaeseongs95.opermand.app.target;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Consistent point-in-time snapshot of all persisted SSH profiles and target servers at a monotonic revision.
 */
public record ManagedTargetSnapshot(
    long version,
    Instant updatedAt,
    List<ManagedProfileRecord> profiles,
    List<ManagedTargetRecord> targets
) {

    public ManagedTargetSnapshot {
        if (version < 0) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        Objects.requireNonNull(updatedAt, "updatedAt");
        profiles = List.copyOf(Objects.requireNonNull(profiles, "profiles"));
        targets = List.copyOf(Objects.requireNonNull(targets, "targets"));
    }
}
