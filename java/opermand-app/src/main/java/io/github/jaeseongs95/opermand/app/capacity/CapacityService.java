package io.github.jaeseongs95.opermand.app.capacity;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.capacity.CapacityDefaults;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.Target;

/**
 * The administrator's override of the queue and concurrency limits. A change is one optimistic-locking update on the single monotonic
 * {@code version} the administrator saw. It is refused while a maintenance reservation holds the installation ({@code MAINTENANCE_ACTIVE}), for a stale
 * version ({@code CAPACITY_REVISION_CONFLICT}), or for a duplicate/unknown target, and no refusal changes the stored value.
 */
@Service
@Order(StartupStep.CAPACITY)
public class CapacityService implements ConcurrencyLimitsSource, StartupStep {

    private static final Logger LOG = LoggerFactory.getLogger(CapacityService.class);
    private static final long INITIAL_VERSION = 1L;

    private record CachedRuntime(CapacityState state) {
        static final CachedRuntime EMPTY = new CachedRuntime(null);
    }

    private final RuntimeCapacityStore store;
    private final MaintenanceStore maintenance;
    private final ConfiguredTargets configuredTargets;
    private final IntSupplier cpus;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;
    private final AtomicReference<CachedRuntime> cachedRuntimeState = new AtomicReference<>();
    private volatile ConcurrencyLimits baseLimits = ConcurrencyLimits.defaults();

    @Autowired
    public CapacityService(RuntimeCapacityStore store, MaintenanceStore maintenance, ConfiguredTargets configuredTargets, IntSupplier availableCpus,
                           PlatformTransactionManager transactionManager) {
        this(store, maintenance, configuredTargets, availableCpus, repeatableReadOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public CapacityService(RuntimeCapacityStore store, MaintenanceStore maintenance, ConfiguredTargets configuredTargets, IntSupplier availableCpus) {
        this(store, maintenance, configuredTargets, availableCpus, TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private CapacityService(RuntimeCapacityStore store, MaintenanceStore maintenance, ConfiguredTargets configuredTargets, IntSupplier cpus,
                            TransactionOperations readTx, TransactionOperations writeTx) {
        this.store = store;
        this.maintenance = maintenance;
        this.configuredTargets = configuredTargets;
        this.cpus = cpus;
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations repeatableReadOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tx;
    }

    @Override
    public void run() {
        CapacityState persisted = readTx.execute(status -> store.read().orElse(null));
        updateCacheMonotonically(cacheEntry(persisted));
    }

    /** Binds startup defaults (observer/unknown budget and bootstrap fallback) before serving requests. */
    public void bindBaseLimits(ConcurrencyLimits baseLimits) {
        this.baseLimits = Objects.requireNonNull(baseLimits, "baseLimits");
    }

    /**
     * Resolves the effective runtime {@link ConcurrencyLimits} combining base defaults, live dynamic target
     * capacities from {@link ConfiguredTargets}, and persisted overrides from {@link RuntimeCapacityStore}.
     */
    @Override
    public ConcurrencyLimits currentLimits() {
        CachedRuntime cached = cachedRuntimeState.get();
        if (cached == null) {
            CapacityState loaded = readTx.execute(status -> store.read().orElse(null));
            cached = updateCacheMonotonically(cacheEntry(loaded));
        }
        return buildEffectiveLimits(baseLimits, configuredTargets.entries(), cached.state());
    }

    /** Builds effective {@link ConcurrencyLimits} from base defaults, configured targets, and optional runtime state. */
    public static ConcurrencyLimits mergeTargetOverrides(ConcurrencyLimits baseLimits, List<Target> targetEntries) {
        return buildEffectiveLimits(baseLimits, targetEntries, null);
    }

    private static ConcurrencyLimits buildEffectiveLimits(
        ConcurrencyLimits baseLimits,
        List<Target> targetEntries,
        CapacityState runtime
    ) {
        ConcurrencyLimits effective = baseLimits;
        for (Target target : targetEntries) {
            if (target.maxConcurrency() instanceof CapacityOverride.Explicit explicit) {
                effective = effective.withTargetConcurrency(target.id(), explicit.capacity());
            }
            if (target.queueCapacity() instanceof CapacityOverride.Explicit explicit) {
                effective = effective.withTargetQueueCapacity(target.id(), explicit.capacity());
            }
        }
        if (runtime != null) {
            effective = effective.withQueueCapacity(runtime.queueCapacity())
                .withGlobalConcurrency(runtime.maxConcurrency());
            for (CapacityState.TargetCapacity tc : runtime.targets()) {
                effective = switch (tc.maxConcurrency()) {
                    case CapacityOverride.Explicit explicit -> effective.withTargetConcurrency(tc.targetId(), explicit.capacity());
                    case CapacityOverride.Inherited ignored -> effective.withoutTargetConcurrency(tc.targetId());
                };
                effective = switch (tc.queueCapacity()) {
                    case CapacityOverride.Explicit explicit -> effective.withTargetQueueCapacity(tc.targetId(), explicit.capacity());
                    case CapacityOverride.Inherited ignored -> effective.withoutTargetQueueCapacity(tc.targetId());
                };
            }
        }
        return effective;
    }

    /** The stored limits; the first call of a new installation stores the defaults (two first writers: the loser rolls back and reads the winner in a fresh read-only TX). */
    public CapacityState current() {
        CapacityState existing = readTx.execute(status -> store.read().orElse(null));
        if (existing != null) {
            updateCacheMonotonically(cacheEntry(existing));
            return existing;
        }
        CapacityState initial = defaults();
        try {
            CapacityState created = Objects.requireNonNull(writeTx.execute(status -> store.initialize(initial)), "capacity");
            updateCacheMonotonically(cacheEntry(created));
            return created;
        } catch (DuplicateKeyException e) {
            LOG.info("Another writer initialized the runtime capacity first; reading the stored state in a fresh transaction", e);
            CapacityState winner = readTx.execute(status -> store.read().orElse(null));
            if (winner == null) {
                throw new IllegalStateException("The runtime capacity row vanished after a duplicate insert", e);
            }
            updateCacheMonotonically(cacheEntry(winner));
            return winner;
        }
    }

    /**
     * Replaces the limits with {@code proposed}, under the version the administrator saw. The version of {@code proposed} is ignored: the store advances the version by 1.
     * Runs inside one transaction: maintenance, version, and target validation are checked against read-only state before any write or default initialization, so a refusal
     * never mutates or initializes the database.
     */
    @Transactional
    public CapacityState update(long expectedVersion, CapacityState proposed) {
        Objects.requireNonNull(proposed, "proposed");
        if (maintenance.occupied()) {
            throw new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE);
        }
        Optional<CapacityState> existing = store.read();
        CapacityState current = existing.orElseGet(this::defaults);
        if (current.version() != expectedVersion) {
            throw new RequestRefusedException(CapacityErrorCode.CAPACITY_REVISION_CONFLICT);
        }
        requireKnownTargets(current, proposed.targets());
        if (existing.isEmpty()) {
            try {
                store.initialize(current);
            } catch (DuplicateKeyException e) {
                throw new RequestRefusedException(CapacityErrorCode.CAPACITY_REVISION_CONFLICT, e);
            }
        }
        CapacityState updated = store.compareAndSet(expectedVersion, proposed);
        publishAfterCommit(updated);
        return updated;
    }

    private void publishAfterCommit(CapacityState updated) {
        CachedRuntime next = cacheEntry(updated);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    updateCacheMonotonically(next);
                }
            });
        } else {
            updateCacheMonotonically(next);
        }
    }

    private CachedRuntime updateCacheMonotonically(CachedRuntime candidate) {
        return cachedRuntimeState.updateAndGet(current -> shouldReplace(current, candidate) ? candidate : current);
    }

    private static boolean shouldReplace(CachedRuntime current, CachedRuntime candidate) {
        if (current == null) {
            return true;
        }
        if (candidate.state() == null) {
            return current.state() == null;
        }
        if (current.state() == null) {
            return true;
        }
        return candidate.state().version() > current.state().version();
    }

    private static CachedRuntime cacheEntry(CapacityState state) {
        return state == null ? CachedRuntime.EMPTY : new CachedRuntime(state);
    }

    private void requireKnownTargets(CapacityState stored, List<CapacityState.TargetCapacity> proposed) {
        Set<TargetId> seen = new HashSet<>();
        Set<TargetId> known = new HashSet<>();
        stored.targets().forEach(target -> known.add(target.targetId()));
        configuredTargets.entries().forEach(target -> known.add(target.id()));
        for (CapacityState.TargetCapacity override : proposed) {
            if (!seen.add(override.targetId())) {
                throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_TARGETS);
            }
            if (!known.contains(override.targetId())) {
                throw new RequestRefusedException(CapacityErrorCode.UNKNOWN_CAPACITY_TARGET);
            }
        }
    }

    private CapacityState defaults() {
        CapacityDefaults installation = new CapacityDefaults(cpus.getAsInt());
        List<CapacityState.TargetCapacity> own = configuredTargets.entries().stream().map(this::overrideOf).toList();
        return new CapacityState(INITIAL_VERSION, installation.queueCapacity(), installation.maxConcurrency(), own);
    }

    private CapacityState.TargetCapacity overrideOf(Target target) {
        return new CapacityState.TargetCapacity(target.id(), target.queueCapacity(), target.maxConcurrency());
    }
}
