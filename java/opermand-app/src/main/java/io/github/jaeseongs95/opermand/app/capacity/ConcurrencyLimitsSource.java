package io.github.jaeseongs95.opermand.app.capacity;

import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;

/**
 * Provides the effective runtime {@link ConcurrencyLimits} reflecting persisted runtime overrides
 * and current dynamic target capacities rather than a frozen startup snapshot.
 */
@FunctionalInterface
public interface ConcurrencyLimitsSource {

    ConcurrencyLimits currentLimits();
}
