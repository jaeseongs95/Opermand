package io.github.jaeseongs95.opermand.store.capacity;

import java.sql.Types;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.relational.core.conversion.DbActionExecutionException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.capacity.CapacityState;
import io.github.jaeseongs95.opermand.app.capacity.RuntimeCapacityStore;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * {@link RuntimeCapacityStore} over {@code runtime_capacity} (one row, Spring Data JDBC {@code @Version}) and {@code runtime_capacity_target}.
 * Transaction boundaries belong to the calling service (Principles 4.4); this repository opens no transactions and uses no savepoints.
 * {@link #initialize} lets {@link org.springframework.dao.DuplicateKeyException} propagate so the caller rolls back the transaction and reads the winner in a fresh read-only transaction.
 */
@Repository
public class JdbcRuntimeCapacityStore implements RuntimeCapacityStore {

    private static final int THE_ROW = 1;
    private static final long FIRST_VERSION = 1L;
    private static final int BATCH_SIZE = 200;

    private final RuntimeCapacityRowRepository capacities;
    private final RuntimeCapacityTargetRowRepository targets;
    private final JdbcAggregateOperations aggregates;
    private final CapacityMapper mapper;
    private final JdbcOperations jdbcOperations;

    public JdbcRuntimeCapacityStore(RuntimeCapacityRowRepository capacities, RuntimeCapacityTargetRowRepository targets, JdbcAggregateOperations aggregates,
                                    CapacityMapper mapper) {
        this(capacities, targets, aggregates, mapper, null);
    }

    @Autowired
    public JdbcRuntimeCapacityStore(RuntimeCapacityRowRepository capacities, RuntimeCapacityTargetRowRepository targets, JdbcAggregateOperations aggregates,
                                    CapacityMapper mapper, JdbcOperations jdbcOperations) {
        this.capacities = capacities;
        this.targets = targets;
        this.aggregates = aggregates;
        this.mapper = mapper;
        this.jdbcOperations = jdbcOperations;
    }

    @Override
    public Optional<CapacityState> read() {
        return load();
    }

    @Override
    public CapacityState initialize(CapacityState initial) {
        requireDistinctTargets(initial);
        Optional<CapacityState> existing = load();
        if (existing.isPresent()) {
            return existing.orElseThrow();
        }
        insertFirst(initial);
        return new CapacityState(FIRST_VERSION, initial.queueCapacity(), initial.maxConcurrency(), initial.targets());
    }

    @Override
    public CapacityState compareAndSet(long expectedVersion, CapacityState next) {
        requireDistinctTargets(next);
        if (expectedVersion < FIRST_VERSION) {
            throw new RequestRefusedException(CapacityErrorCode.CAPACITY_REVISION_CONFLICT);
        }
        RuntimeCapacityRow saved;
        try {
            saved = capacities.save(mapper.row(next, expectedVersion));
        } catch (OptimisticLockingFailureException e) {
            throw new RequestRefusedException(CapacityErrorCode.CAPACITY_REVISION_CONFLICT, e);
        } catch (DbActionExecutionException e) {
            if (e.getCause() instanceof OptimisticLockingFailureException) {
                throw new RequestRefusedException(CapacityErrorCode.CAPACITY_REVISION_CONFLICT, e);
            }
            throw e;
        }
        targets.deleteAllTargets();
        insertTargetOverrides(mapper.targetRows(next));
        return new CapacityState(saved.version(), next.queueCapacity(), next.maxConcurrency(), next.targets());
    }

    private Optional<CapacityState> load() {
        return capacities.findById(THE_ROW).map(row -> mapper.state(row, targets.findAllOrdered()));
    }

    private void insertFirst(CapacityState initial) {
        aggregates.insert(mapper.row(initial, FIRST_VERSION));
        insertTargetOverrides(mapper.targetRows(initial));
    }

    private void insertTargetOverrides(List<RuntimeCapacityTargetRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        if (jdbcOperations != null) {
            jdbcOperations.batchUpdate(
                "INSERT INTO runtime_capacity_target (target_id, queue_capacity, max_concurrency) VALUES (?, ?, ?)",
                rows,
                BATCH_SIZE,
                (ps, row) -> {
                    ps.setString(1, row.targetId());
                    if (row.queueCapacity() != null) {
                        ps.setInt(2, row.queueCapacity());
                    } else {
                        ps.setNull(2, Types.INTEGER);
                    }
                    if (row.maxConcurrency() != null) {
                        ps.setInt(3, row.maxConcurrency());
                    } else {
                        ps.setNull(3, Types.INTEGER);
                    }
                }
            );
            return;
        }
        for (RuntimeCapacityTargetRow row : rows) {
            aggregates.insert(row);
        }
    }

    private void requireDistinctTargets(CapacityState state) {
        Set<String> seen = new HashSet<>();
        for (CapacityState.TargetCapacity target : state.targets()) {
            if (!seen.add(target.targetId().value())) {
                throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_TARGETS);
            }
        }
    }
}
