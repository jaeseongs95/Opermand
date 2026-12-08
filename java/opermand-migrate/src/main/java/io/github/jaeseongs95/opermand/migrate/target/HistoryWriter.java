package io.github.jaeseongs95.opermand.migrate.target;

import java.time.Instant;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.migrate.plan.ImportPlan;
import io.github.jaeseongs95.opermand.migrate.plan.Step;
import io.github.jaeseongs95.opermand.store.journal.JdbcClaimStore;
import io.github.jaeseongs95.opermand.store.journal.JdbcOperationJournal;

/**
 * Writes one planned operation into the 3.0 store through the store's own journal and claim store, the same transitions the server runs (never a direct SQL write): intake
 * with the 2.x id, key and time, then each step with the instant of the 2.x event it stands for. The caller runs all writes of a migration in one transaction, so a failure
 * anywhere leaves nothing behind.
 *
 * <p>The claim is made under limits that cannot refuse: the migration is not a dispatcher, and the limits of the running server (the concurrency, the unknown budget) are not
 * the migration's to apply; each claimed operation is settled in the same call, so no slot stays taken. The unknown budget of the server is checked beforehand
 * ({@code MigrationRun}), because the operations imported as unknown count against it later.
 */
public final class HistoryWriter {

    private static final ConcurrencyLimits UNLIMITED = ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(Integer.MAX_VALUE))
        .withTargetConcurrency(new Capacity(Integer.MAX_VALUE)).withUnknownBudget(new Capacity(Integer.MAX_VALUE));

    interface StoreAdapter {
        Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at);

        Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at);

        Operation save(Operation next, long expectedVersion);
    }

    private final StoreAdapter store;

    HistoryWriter(JdbcOperationJournal journal, JdbcClaimStore claims) {
        this(new StoreAdapter() {
            @Override
            public Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at) {
                return journal.acceptForImport(spec, admission, id, at);
            }

            @Override
            public Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at) {
                return claims.claimForImport(id, expectedVersion, limits, at);
            }

            @Override
            public Operation save(Operation next, long expectedVersion) {
                return journal.save(next, expectedVersion);
            }
        });
    }

    HistoryWriter(StoreAdapter store) {
        this.store = store;
    }

    public void write(ImportPlan plan) {
        Operation current = store.accept(plan.spec(), plan.admission(), plan.id(), plan.createdAt());
        for (Step step : plan.steps()) {
            if (step instanceof Step.Claim claim) {
                current = store.claim(plan.id(), current.version(), UNLIMITED, claim.at())
                    .orElseThrow(() -> new IllegalStateException("The store did not claim operation " + plan.id().value()));
            } else {
                current = store.save(step.advance(current), current.version());
            }
        }
    }
}
