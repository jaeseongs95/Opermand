package io.github.jaeseongs95.opermand.server.config;

import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.Target;

/** Immutable list of {@link Target} entries bound from {@code BRIDGE_TARGETS} JSON (stage 4 design A.1, S4-ST-06). */
public record ConfiguredTargetList(List<Target> targets) {

    public static final ConfiguredTargetList EMPTY = new ConfiguredTargetList(List.of());

    public ConfiguredTargetList {
        Objects.requireNonNull(targets, "targets");
        targets = List.copyOf(targets);
    }

    public boolean isEmpty() {
        return targets.isEmpty();
    }
}
