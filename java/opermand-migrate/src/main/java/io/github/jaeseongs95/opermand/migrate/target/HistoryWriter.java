package io.github.jaeseongs95.opermand.migrate.target;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.migrate.plan.ImportPlan;
import io.github.jaeseongs95.opermand.migrate.plan.Step;
import io.github.jaeseongs95.opermand.store.journal.JdbcClaimStore;
import io.github.jaeseongs95.opermand.store.journal.JdbcOperationJournal;
import io.github.jaeseongs95.opermand.store.journal.PreparedImportAttachments;

/**
 * Writes one planned operation into the 3.0 store through the store's own journal and claim store, the same transitions the server runs (never a direct SQL write): intake
 * with the 2.x id, key and time, then each step with the instant of the 2.x event it stands for. The caller runs all writes of a migration in one transaction, so a failure
 * anywhere leaves nothing behind.
 *
 * <p>Encrypted body attachments may be prepared outside the database transaction via {@link #prepare(ImportPlan)} and written via {@link #write(PreparedPlan)}, with
 * {@link #discard(PreparedPlan)} releasing any unconsumed files if preparation or the transaction fails.
 *
 * <p>The claim is made under limits that cannot refuse: the migration is not a dispatcher, and the limits of the running server (the concurrency, the unknown budget) are not
 * the migration's to apply; each claimed operation is settled in the same call, so no slot stays taken. The unknown budget of the server is checked beforehand
 * ({@code MigrationRun}), because the operations imported as unknown count against it later.
 */
public final class HistoryWriter {

    private static final ConcurrencyLimits UNLIMITED = ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(Integer.MAX_VALUE))
        .withTargetConcurrency(new Capacity(Integer.MAX_VALUE)).withUnknownBudget(new Capacity(Integer.MAX_VALUE));

    /** One {@link ImportPlan} paired with encrypted attachments already prepared outside the database transaction. */
    public record PreparedPlan(ImportPlan plan, PreparedImportAttachments inputAttachments, Map<Integer, PreparedImportAttachments> stepResultAttachments) {
        public PreparedPlan {
            stepResultAttachments = Map.copyOf(stepResultAttachments);
        }
    }

    public interface StoreAdapter {
        default PreparedImportAttachments prepareInput(OperationInput input) {
            return null;
        }

        default PreparedImportAttachments prepareResult(RecordedResult result) {
            return null;
        }

        default void discard(PreparedImportAttachments prepared) {
            // No-op for in-memory adapters without attachment storage.
        }

        Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at);

        default Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at, PreparedImportAttachments prepared) {
            return accept(spec, admission, id, at);
        }

        Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at);

        default Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at, Operation current) {
            return claim(id, expectedVersion, limits, at);
        }

        Operation save(Operation next, long expectedVersion);

        default Operation save(Operation next, long expectedVersion, PreparedImportAttachments prepared) {
            return save(next, expectedVersion);
        }
    }

    private final StoreAdapter store;

    HistoryWriter(JdbcOperationJournal journal, JdbcClaimStore claims) {
        this(new StoreAdapter() {
            @Override
            public PreparedImportAttachments prepareInput(OperationInput input) {
                return journal.prepareInputForImport(input);
            }

            @Override
            public PreparedImportAttachments prepareResult(RecordedResult result) {
                return journal.prepareResultForImport(result);
            }

            @Override
            public void discard(PreparedImportAttachments prepared) {
                journal.discardPreparedForImport(prepared);
            }

            @Override
            public Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at) {
                return journal.acceptForImport(spec, admission, id, at);
            }

            @Override
            public Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at, PreparedImportAttachments prepared) {
                return journal.acceptForImport(spec, admission, id, at, prepared);
            }

            @Override
            public Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at) {
                return claims.claimForImport(id, expectedVersion, limits, at);
            }

            @Override
            public Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at, Operation current) {
                return claims.claimForImport(id, expectedVersion, limits, at, current);
            }

            @Override
            public Operation save(Operation next, long expectedVersion) {
                return journal.save(next, expectedVersion);
            }

            @Override
            public Operation save(Operation next, long expectedVersion, PreparedImportAttachments prepared) {
                return journal.saveForImport(next, expectedVersion, prepared);
            }
        });
    }

    public HistoryWriter(StoreAdapter store) {
        this.store = store;
    }

    /** Encrypts and writes all input and settled-result attachments for {@code plan} outside any database transaction. */
    public PreparedPlan prepare(ImportPlan plan) {
        PreparedImportAttachments inputAttachments = store.prepareInput(plan.spec().input());
        Map<Integer, PreparedImportAttachments> stepResults = new HashMap<>();
        try {
            Operation simulated = Operation.admit(plan.spec(), plan.id(), plan.createdAt(), plan.admission());
            int index = 0;
            for (Step step : plan.steps()) {
                boolean wasSettled = simulated.snapshot().settlement() instanceof Settlement.Settled;
                simulated = step.advance(simulated);
                if (!wasSettled && simulated.snapshot().settlement() instanceof Settlement.Settled settled) {
                    PreparedImportAttachments preparedResult = store.prepareResult(settled.result());
                    if (preparedResult != null) {
                        stepResults.put(index, preparedResult);
                    }
                }
                index++;
            }
            return new PreparedPlan(plan, inputAttachments, stepResults);
        } catch (RuntimeException | Error e) {
            discardQuietly(inputAttachments, e);
            for (PreparedImportAttachments resultAttachments : stepResults.values()) {
                discardQuietly(resultAttachments, e);
            }
            throw e;
        }
    }

    private void discardQuietly(PreparedImportAttachments prepared, Throwable primary) {
        if (prepared == null) {
            return;
        }
        try {
            store.discard(prepared);
        } catch (RuntimeException | Error discardEx) {
            primary.addSuppressed(discardEx);
        }
    }

    /** Discards all prepared attachment files belonging to {@code prepared} after preparation failure or transaction rollback. */
    public void discard(PreparedPlan prepared) {
        if (prepared == null) {
            return;
        }
        Throwable primary = null;
        if (prepared.inputAttachments() != null) {
            try {
                store.discard(prepared.inputAttachments());
            } catch (RuntimeException | Error ex) {
                primary = ex;
            }
        }
        for (PreparedImportAttachments resultAttachments : prepared.stepResultAttachments().values()) {
            if (resultAttachments != null) {
                try {
                    store.discard(resultAttachments);
                } catch (RuntimeException | Error ex) {
                    if (primary == null) {
                        primary = ex;
                    } else {
                        primary.addSuppressed(ex);
                    }
                }
            }
        }
        if (primary != null) {
            if (primary instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) primary;
        }
    }

    public void write(ImportPlan plan) {
        Operation current = store.accept(plan.spec(), plan.admission(), plan.id(), plan.createdAt());
        for (Step step : plan.steps()) {
            if (step instanceof Step.Claim(Instant at)) {
                current = store.claim(plan.id(), current.version(), UNLIMITED, at, current)
                    .orElseThrow(() -> new IllegalStateException("The store did not claim operation " + plan.id().value()));
            } else {
                current = store.save(step.advance(current), current.version());
            }
        }
    }

    /** Writes a plan whose encrypted attachments were already prepared via {@link #prepare(ImportPlan)} outside the DB transaction. */
    public void write(PreparedPlan prepared) {
        ImportPlan plan = prepared.plan();
        Operation current = store.accept(plan.spec(), plan.admission(), plan.id(), plan.createdAt(), prepared.inputAttachments());
        int index = 0;
        for (Step step : plan.steps()) {
            if (step instanceof Step.Claim(Instant at)) {
                current = store.claim(plan.id(), current.version(), UNLIMITED, at, current)
                    .orElseThrow(() -> new IllegalStateException("The store did not claim operation " + plan.id().value()));
            } else {
                current = store.save(step.advance(current), current.version(), prepared.stepResultAttachments().get(index));
            }
            index++;
        }
    }
}
