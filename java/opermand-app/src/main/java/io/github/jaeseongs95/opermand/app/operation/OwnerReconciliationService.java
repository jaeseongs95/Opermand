package io.github.jaeseongs95.opermand.app.operation;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;

/**
 * {@link OwnerReconciliation} over the journal (B-10a, B-12). The domain decides the transition ({@code Operation.reconcile}: the only way out of
 * {@code UNKNOWN}, keeping the recorded result); this service persists the transition and {@code OPERATION_RECONCILED} audit record in one transaction (audit failure
 * rolls back the reconciliation), then announces the committed state via {@link OperationWrites#announce(Operation)}.
 */
@Service
public class OwnerReconciliationService implements OwnerReconciliation {

    private final OperationJournal journal;
    private final OperationQueueView queueView;
    private final ConcurrencyLimitsSource limitsSource;
    private final OperationWrites writes;
    private final AuditLog auditLog;
    private final Clock clock;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;

    @Autowired
    public OwnerReconciliationService(OperationJournal journal, OperationQueueView queueView, ConcurrencyLimitsSource limitsSource, OperationWrites writes,
                                      AuditLog auditLog, Clock clock, PlatformTransactionManager transactionManager) {
        this(journal, queueView, limitsSource, writes, auditLog, clock, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public OwnerReconciliationService(OperationJournal journal, OperationQueueView queueView, ConcurrencyLimits limits, OperationWrites writes, AuditLog auditLog,
                                      Clock clock) {
        this(journal, queueView, () -> Objects.requireNonNull(limits, "limits"), writes, auditLog, clock,
            TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private OwnerReconciliationService(OperationJournal journal, OperationQueueView queueView, ConcurrencyLimitsSource limitsSource, OperationWrites writes,
                                       AuditLog auditLog, Clock clock, TransactionOperations readTx, TransactionOperations writeTx) {
        this.journal = journal;
        this.queueView = queueView;
        this.limitsSource = Objects.requireNonNull(limitsSource, "limitsSource");
        this.writes = writes;
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.clock = clock;
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    @Override
    public ReconciliationBacklog backlog() {
        return Objects.requireNonNull(readTx.execute(status -> new ReconciliationBacklog(queueView.counts().of(OperationState.UNKNOWN),
            limitsSource.currentLimits().unknownBudgetLimit().value())),
            "backlog");
    }

    @Override
    public List<Operation> awaiting(TargetFilter target, int limit) {
        Objects.requireNonNull(target, "target");
        return Objects.requireNonNull(readTx.execute(status -> queueView.fetchInStates(Set.of(OperationState.UNKNOWN), target, limit)), "awaiting").get();
    }

    @Override
    public ReconcileOutcome reconcile(OperationId id, ReconciliationEvidence evidence) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(evidence, "evidence");
        Operation current = Objects.requireNonNull(readTx.execute(status -> journal.fetch(id)), "operation").get().orElse(null);
        if (current == null) {
            return new ReconcileOutcome.NotFound(id);
        }
        if (current.state() != OperationState.UNKNOWN) {
            return new ReconcileOutcome.NotWaiting(current);
        }
        Operation next = current.reconcile(evidence, clock.instant());
        Operation stored;
        try {
            stored = Objects.requireNonNull(writeTx.execute(status -> {
                Operation saved = journal.save(next, current.version());
                auditLog.append(new AuditEvent(AuditAction.OPERATION_RECONCILED, new AuditSubject.OperationSubject(id), AuditActorKind.OWNER, null,
                    "evidence " + nameOf(evidence) + " state " + saved.state().wire()));
                return saved;
            }), "stored");
        } catch (RequestRefusedException e) {
            if (e.code() != OperationErrorCode.OPERATION_VERSION_CONFLICT) {
                throw e;
            }
            Operation latest = Objects.requireNonNull(readTx.execute(status -> journal.fetch(id)), "latest").get().orElseThrow();
            return new ReconcileOutcome.Conflicted(latest);
        }
        writes.announce(stored);
        return new ReconcileOutcome.Reconciled(stored, backlog());
    }

    private static String nameOf(ReconciliationEvidence evidence) {
        return switch (evidence) {
            case ReconciliationEvidence.Completed completed -> "completed";
            case ReconciliationEvidence.Failed failed -> "failed";
            case ReconciliationEvidence.NeverRan neverRan -> "never-ran";
        };
    }
}
