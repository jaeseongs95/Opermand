package io.github.jaeseongs95.opermand.app.target;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.Target;

/**
 * Persistent target record combining domain {@link Target} configuration with provenance and update timestamp.
 */
public record ManagedTargetRecord(Target target, TargetOrigin origin, Instant updatedAt) {

    public ManagedTargetRecord {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }
}
