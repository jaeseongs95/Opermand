package io.github.jaeseongs95.opermand.app.operation;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.WaitResult;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;

/**
 * Looking at an operation and cancelling it (2.x {@code operations.mjs}, cases B-234, B-240 to B-242, B-193, B-194). Both re-check the target revision: an operation is
 * bound to the revision it was approved for, and a target that changed since is {@code TARGET_REVISION_CONFLICT}, before and after a wait.
 */
@Service
public class OperationsService {

    private final OperationJournal journal;
    private final CurrentTargets targets;
    private final ChangeWaiters waiters;
    private final RunningExecutions running;
    private final OperationWrites writes;
    private final OutcomeAudit outcomes;
    private final Clock clock;
    private final TransactionOperations readTx;

    @Autowired
    public OperationsService(OperationJournal journal, CurrentTargets targets, ChangeWaiters waiters, RunningExecutions running, OperationWrites writes,
                             OutcomeAudit outcomes, Clock clock, PlatformTransactionManager transactionManager) {
        this(journal, targets, waiters, running, writes, outcomes, clock, readOnly(transactionManager));
    }

    public OperationsService(OperationJournal journal, CurrentTargets targets, ChangeWaiters waiters, RunningExecutions running, OperationWrites writes,
                             OutcomeAudit outcomes, Clock clock) {
        this(journal, targets, waiters, running, writes, outcomes, clock, TransactionOperations.withoutTransaction());
    }

    private OperationsService(OperationJournal journal, CurrentTargets targets, ChangeWaiters waiters, RunningExecutions running, OperationWrites writes,
                              OutcomeAudit outcomes, Clock clock, TransactionOperations readTx) {
        this.journal = journal;
        this.targets = targets;
        this.waiters = waiters;
        this.running = running;
        this.writes = writes;
        this.outcomes = outcomes;
        this.clock = clock;
        this.readTx = readTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    /**
     * The operation, after it waited up to {@code wait} for a change (no wait at all for a zero wait or a terminal operation). A running operation is returned as it
     * is, never waited for to its end by default (B-242). A caller that stops waiting ({@code cancel}) ends only its wait: the operation is not cancelled (B-193).
     */
    public CompletionStage<Observation> observe(OperationId id, Duration wait, CancelToken cancel) {
        Operation first = require(id);
        return observeLoaded(id, first, wait, cancel);
    }

    /**
     * Caller-scoped variant of {@link #observe(OperationId, Duration, CancelToken)}:
     * refuses operations owned by another caller with {@link RequestErrorCode#OPERATION_NOT_FOUND}.
     */
    public CompletionStage<Observation> observe(OperationId id, Duration wait, CancelToken cancel, OwnerId caller) {
        Objects.requireNonNull(caller, "caller");
        Operation first = requireOwned(id, caller);
        return observeLoaded(id, first, wait, cancel);
    }

    private CompletionStage<Observation> observeLoaded(OperationId id, Operation first, Duration wait, CancelToken cancel) {
        targets.requireAt(first.targetId(), first.targetRevision());
        boolean waits = !wait.isZero() && !wait.isNegative() && !first.state().isTerminal();
        if (!waits) {
            return CompletableFuture.completedStage(new Observation(first, false));
        }
        long seen = first.version();
        CompletableFuture<WaitResult> pending = waiters.await(id, seen, wait, cancel);
        Operation again = require(id);
        if (again.version() != seen) {
            pending.cancel(false);
            return CompletableFuture.completedStage(observed(again, seen));
        }
        return pending.thenApply(result -> observed(require(id), seen));
    }

    /**
     * Waits on a bounded batch of {@code (operationId -> afterVersion)} pairs using a single observer capacity slot.
     */
    public CompletionStage<WaitResult> awaitAny(Map<OperationId, Long> afterVersions, Duration timeout, CancelToken cancel) {
        return waiters.awaitAny(afterVersions, timeout, cancel);
    }

    /**
     * Checks whether the target of {@code operation} is still at {@code operation.targetRevision()} without
     * mutating state. Terminal operations are exempt so completed outcomes are never hidden by later target edits.
     */
    public boolean isTargetRevisionCurrent(Operation operation) {
        Objects.requireNonNull(operation, "operation");
        if (operation.state().isTerminal()) {
            return true;
        }
        try {
            targets.requireAt(operation.targetId(), operation.targetRevision());
            return true;
        } catch (RequestRefusedException ex) {
            if (ex.code() == RequestErrorCode.TARGET_REVISION_CONFLICT) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Cancels the operation itself (no replacement is submitted, B-241): before dispatch it is cancelled at once, while it runs it becomes {@code TERMINATING} and the
     * running execution is asked to stop; the stop is not confirmed until the executor settles (B-194). An operation that already ended is returned unchanged.
     */
    public Operation cancel(OperationId id) {
        Operation operation = require(id);
        return cancelLoaded(id, operation);
    }

    /**
     * Caller-scoped variant of {@link #cancel(OperationId)}:
     * refuses operations owned by another caller with {@link RequestErrorCode#OPERATION_NOT_FOUND}.
     */
    public Operation cancel(OperationId id, OwnerId caller) {
        Objects.requireNonNull(caller, "caller");
        Operation operation = requireOwned(id, caller);
        return cancelLoaded(id, operation);
    }

    private Operation cancelLoaded(OperationId id, Operation operation) {
        targets.requireAt(operation.targetId(), operation.targetRevision());
        Operation next = operation.requestCancel(clock.instant());
        if (next.version() == operation.version()) {
            return operation;
        }
        Operation stored = writes.store(next, operation.version());
        if (stored.state() == OperationState.TERMINATING) {
            running.cancel(id);
        } else if (stored.state().isTerminal()) {
            outcomes.recordOutcome(stored);
        }
        return stored;
    }

    private Observation observed(Operation operation, long seen) {
        targets.requireAt(operation.targetId(), operation.targetRevision());
        return new Observation(operation, operation.version() == seen && !operation.state().isTerminal());
    }

    private Operation requireOwned(OperationId id, OwnerId caller) {
        Operation operation = require(id);
        if (!operation.owner().equals(caller)) {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
        }
        return operation;
    }

    private Operation require(OperationId id) {
        Supplier<Optional<Operation>> fetched = Objects.requireNonNull(readTx.execute(status -> journal.fetch(id)), "fetched");
        return fetched.get().orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
    }
}
