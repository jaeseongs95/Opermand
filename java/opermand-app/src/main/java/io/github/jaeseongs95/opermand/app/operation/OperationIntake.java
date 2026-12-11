package io.github.jaeseongs95.opermand.app.operation;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.app.attachment.PreparedOperationAttachments;
import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.approval.MaintenanceState;
import io.github.jaeseongs95.opermand.domain.approval.StartDecision;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;

/**
 * How an operation enters and is approved (stage 3 design 8.2 groups G5 and G6, cases B-233 to B-239 and A-142 to A-145). The domain decides everything it can
 * ({@link ApprovalPolicy}, {@link OperationScheduler}, {@link Operation}); this class reads the facts, asks, writes and announces.
 *
 * <ul>
 *   <li>{@link #submit}: an operation is accepted once per request key (the journal makes the key unique, so two callers with the same key and contract get the same
 *       operation and one admission). The owner's rule judges it at once ({@link ApprovalJudge}) and the first stored state is the judgement: queued, denied, or pending
 * . A queued operation needs room in the execution queue before anything is written; a full queue is a capacity error and nothing is stored.
 *   <li>{@link #approve}: the owner's button for a pending operation: the guards of the start, the room in the execution queue, then the audit that must be durable
 * <em>before</em> the operation is queued, then the queue.
 *   <li>{@link #deny}: the owner refuses a pending operation; the audit of the outcome follows the stored outcome.
 * </ul>
 */
@Service
public class OperationIntake {

    private static final Logger LOG = LoggerFactory.getLogger(OperationIntake.class);

    private final OperationJournal journal;
    private final OperationQueueView queueView;
    private final MaintenanceView maintenance;
    private final CurrentTargets targets;
    private final ApprovalPolicy approvalPolicy;
    private final ApprovalJudge judge;
    private final OperationIdGenerator ids;
    private final OperationScheduler scheduler;
    private final ConcurrencyLimitsSource limitsSource;
    private final AdmissionGate gate;
    private final AuditGate audit;
    private final OutcomeAudit outcomes;
    private final OperationWrites writes;
    private final OperationAttachmentPreparer attachments;
    private final IntakeRateLimiter rateLimiter;
    private final Clock clock;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;

    @Autowired
    public OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                           ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimitsSource limitsSource, AdmissionGate gate, AuditGate audit,
                           OutcomeAudit outcomes, OperationWrites writes, OperationAttachmentPreparer attachments, IntakeRateLimiter rateLimiter, Clock clock,
                           PlatformTransactionManager transactionManager) {
        this(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler, limitsSource, gate, audit, outcomes, writes, attachments, rateLimiter, clock,
            readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                           ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimits limits, AdmissionGate gate, AuditGate audit,
                           OutcomeAudit outcomes, OperationWrites writes, OperationAttachmentPreparer attachments, IntakeRateLimiter rateLimiter, Clock clock,
                           PlatformTransactionManager transactionManager) {
        this(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler, () -> Objects.requireNonNull(limits, "limits"),
            gate, audit, outcomes, writes, attachments, rateLimiter, clock, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                           ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimits limits, AdmissionGate gate, AuditGate audit,
                           OutcomeAudit outcomes, OperationWrites writes, Clock clock) {
        this(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler, limits, gate, audit, outcomes, writes,
            IntakeRateLimiter.unlimited(clock), clock);
    }

    public OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                           ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimits limits, AdmissionGate gate, AuditGate audit,
                           OutcomeAudit outcomes, OperationWrites writes, IntakeRateLimiter rateLimiter, Clock clock) {
        this(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler, () -> limits, gate, audit, outcomes, writes,
            OperationAttachmentPreparer.none(), rateLimiter, clock, TransactionOperations.withoutTransaction(),
            TransactionOperations.withoutTransaction());
    }

    public OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                           ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimitsSource limitsSource, AdmissionGate gate, AuditGate audit,
                           OutcomeAudit outcomes, OperationWrites writes, IntakeRateLimiter rateLimiter, Clock clock) {
        this(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler, limitsSource, gate, audit, outcomes, writes,
            OperationAttachmentPreparer.none(), rateLimiter, clock, TransactionOperations.withoutTransaction(),
            TransactionOperations.withoutTransaction());
    }

    private OperationIntake(OperationJournal journal, OperationQueueView queueView, MaintenanceView maintenance, CurrentTargets targets, ApprovalPolicy approvalPolicy,
                            ApprovalJudge judge, OperationIdGenerator ids, OperationScheduler scheduler, ConcurrencyLimitsSource limitsSource, AdmissionGate gate, AuditGate audit,
                            OutcomeAudit outcomes, OperationWrites writes, OperationAttachmentPreparer attachments, IntakeRateLimiter rateLimiter, Clock clock,
                            TransactionOperations readTx, TransactionOperations writeTx) {
        this.journal = journal;
        this.queueView = queueView;
        this.maintenance = maintenance;
        this.targets = targets;
        this.approvalPolicy = approvalPolicy;
        this.judge = judge;
        this.ids = ids;
        this.scheduler = scheduler;
        this.limitsSource = Objects.requireNonNull(limitsSource, "limitsSource");
        this.gate = gate;
        this.audit = audit;
        this.outcomes = outcomes;
        this.writes = writes;
        this.attachments = Objects.requireNonNull(attachments, "attachments");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.clock = clock;
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    /**
     * Accepts the operation, or returns the one the same request key and contract was accepted as earlier (idempotent, answered before any capacity is looked at). The
     * target must still be at the revision the request holds; maintenance and a full request store refuse before anything is written, each with its own code. The operation
     * is judged by the owner's rule and stored once, in the state the judgement gives: {@code queued}, {@code denied} or {@code pending}.
     *
     * <p>The audit comes first: the id and the time are made here, the lines {@code submitted} and then {@code execution-queued}
     * or {@code denied} are written, and only then is the row stored, so a row that a dispatcher can claim never exists without its audit, and an audit that does not become
     * durable stores nothing. When the row is not stored after its audit (the room in the queue was gone at the moment of the insert, a lost race, a second line that did not
     * become durable), a {@code not-stored} line is tried once ({@link AuditAction#NOT_STORED}); if that line fails too, its failure is added to the exception that is thrown.
     *
     * <p><b>What a reader of the audit log must know:</b> the journal is the record of an operation. An id that is in the audit log only, with no row in the journal, is an
     * operation that was never stored. A {@code not-stored} line that is left when the outcome of the commit is not known does not overrule the journal either: the journal
     * wins. The same holds for an operation that has a row: when its audit lines and its state in the journal disagree (an approval whose {@code execution-queued} line is
     * followed by {@code not-stored}, or only by a crash), the state in the journal is the state. Nothing cleans such ids or lines up at a restart.
     *
     * @throws RequestRefusedException {@code TARGET_UNAVAILABLE}, {@code TARGET_REVISION_CONFLICT}, {@code MAINTENANCE_ACTIVE}, {@code REQUEST_CAPACITY_EXCEEDED}, the code
     *     of the queue limit that is reached (for a judgement that queues, when the queue is full), {@code OPERATION_KEY_CONFLICT} (the key was used with another contract),
     *     {@code OPERATION_VERSION_CONFLICT} (two operations took the same place in the queue; nothing was stored and nothing was attempted, the answer is retryable, and
     *     sending the same key again is safe because the key is idempotent)
     * @throws DispatchRefusedException the audit did not become durable ({@link DispatchStage#DECISION_AUDIT}); nothing is stored
     */
    public Operation submit(NewOperation spec) {
        return accept(spec, ids::next);
    }

    /**
     * {@link #submit(NewOperation)} for a caller that made the id of the operation before the call, because it records which operation it is about to start (the reserved
     * action of a staged file). The id is used when the operation is new; when the key was accepted before, the answer is that operation, whatever its id.
     */
    public Operation submit(NewOperation spec, OperationId id) {
        Objects.requireNonNull(id, "id");
        return accept(spec, () -> id);
    }

    private Operation accept(NewOperation spec, Supplier<OperationId> newId) {
        ResolvedTarget target = targets.requireAt(spec.targetId(), spec.targetRevision());
        Optional<Operation> known = Objects.requireNonNull(readTx.execute(status -> journal.fetchByRequestKey(spec.requestKey())), "known").get();
        if (known.isPresent()) {
            if (!known.orElseThrow().hasContract(spec.contractDigest())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT);
            }
            return known.orElseThrow();
        }
        rateLimiter.acquire();
        readTx.executeWithoutResult(status -> gate.require(approvalPolicy.admit(maintenance.state(), queueView.counts())));
        Admission admission = judge.judge(spec, target);
        Runnable room = admission instanceof Admission.Queue ? () -> requireRoomInQueue(spec.targetId()) : () -> { };
        if (admission instanceof Admission.Queue) {
            readTx.executeWithoutResult(status -> room.run());
        }
        OperationId id = newId.get();
        Instant at = clock.instant();
        auditBeforeStoring(id, spec, admission);
        PreparedOperationAttachments prepared;
        try {
            prepared = attachments.prepareInput(spec.input());
        } catch (RuntimeException e) {
            endAuditLines(DispatchStage.DECISION_AUDIT, id, e);
            throw e;
        }
        JournalInsert inserted;
        try {
            inserted = Objects.requireNonNull(writeTx.execute(status -> journal.acceptDeferred(spec, admission, id, at, prepared, room)), "insert").get();
        } catch (DuplicateKeyException e) {
            attachments.discard(prepared);
            // The write transaction rolled back cleanly (PostgreSQL-safe, no 25P02): check whether a peer won the request_key or ready_sequence in a fresh read-only transaction.
            Optional<Operation> winner = Objects.requireNonNull(readTx.execute(status -> journal.fetchByRequestKey(spec.requestKey())), "winner").get();
            if (winner.isEmpty()) {
                RequestRefusedException conflict = new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT, true, ExecutionAttempt.NOT_ATTEMPTED, e);
                endAuditLines(DispatchStage.DECISION_AUDIT, id, conflict);
                throw conflict;
            }
            Operation storedWinner = winner.orElseThrow();
            if (!storedWinner.hasContract(spec.contractDigest())) {
                RequestRefusedException keyConflict = new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT, e);
                endAuditLines(DispatchStage.DECISION_AUDIT, id, keyConflict);
                throw keyConflict;
            }
            inserted = new JournalInsert.Existing(storedWinner);
        } catch (RuntimeException e) {
            attachments.discard(prepared);
            endAuditLines(DispatchStage.DECISION_AUDIT, id, e);
            throw e;
        }
        if (!prepared.isConsumed()) {
            attachments.discard(prepared);
        }
        return switch (inserted) {
            case JournalInsert.Existing existing -> {
                audit.appendAfter(new AuditEvent(AuditAction.NOT_STORED, id, "not stored: the key was stored by another request"));
                yield existing.operation();
            }
            case JournalInsert.Inserted stored -> {
                writes.announce(stored.operation());
                yield stored.operation();
            }
        };
    }

    /**
     * Writes {@code submitted} and then the line of the judgement. A {@code submitted} that fails leaves no line, so nothing needs an end. When a later line fails, the
     * {@code not-stored} line is tried once; if it fails too, that failure is added to the refusal as suppressed and the refusal of the first failure is the one thrown.
     */
    private void auditBeforeStoring(OperationId id, NewOperation spec, Admission admission) {
        audit.appendBefore(DispatchStage.DECISION_AUDIT, new AuditEvent(AuditAction.SUBMITTED, id, "kind " + spec.kind().wire() + " createdBy=" + spec.owner().value()));
        try {
            switch (admission) {
                case Admission.Queue queue ->
                    audit.appendBefore(DispatchStage.DECISION_AUDIT, new AuditEvent(AuditAction.EXECUTION_QUEUED, id, "authority " + queue.authority().mode().wire()));
                case Admission.Deny deny -> audit.appendBefore(DispatchStage.DECISION_AUDIT, new AuditEvent(AuditAction.DENIED, id, ""));
                case Admission.Review review -> {
                    // Waits for the owner; nothing more to audit.
                }
            }
        } catch (DispatchRefusedException refused) {
            try {
                audit.appendBefore(DispatchStage.DECISION_AUDIT, new AuditEvent(AuditAction.NOT_STORED, id, "not stored: the audit of the judgement did not become durable"));
            } catch (DispatchRefusedException ending) {
                refused.addSuppressed(ending);
            }
            throw refused;
        }
    }

    /**
     * Tries once to end the audit lines of an operation whose write failed after its audit became durable, with a {@code not-stored} line that names the code of the failure. If
     * that line fails too, its failure is added to {@code cause} as suppressed and logged, and the caller throws {@code cause}. {@code stage} is the audit stage of the caller.
     */
    private void endAuditLines(DispatchStage stage, OperationId id, RuntimeException cause) {
        String why = cause instanceof RequestRefusedException refused ? refused.code().name() : cause.getClass().getSimpleName();
        try {
            audit.appendBefore(stage, new AuditEvent(AuditAction.NOT_STORED, id, "not stored: " + why));
        } catch (DispatchRefusedException ending) {
            cause.addSuppressed(ending);
            LOG.warn("The not-stored line of operation {} could not be written", id.value(), ending);
        }
    }

    private void requireRoomInQueue(TargetId target) {
        ConcurrencyLimits limits = limitsSource.currentLimits();
        gate.require(scheduler.admitToQueue(target, queueView.schedulingView(limits, clock.instant(), limits.queueCapacity().value())));
    }

    /**
     * Queues a pending operation on the owner's approval (the button of the management screen). The refusal of a guard is a {@code DispatchRefusedException} that names
     * the reason and the step; an operation that is not pending, such as one the rule already queued, is refused at {@code REQUEST_STATE}. An audit that did not become
     * durable stops the operation at {@link DispatchStage#START_AUDIT} and leaves it pending (2.x wrote {@code execution-queued} at that step).
     *
     * @throws RequestRefusedException {@code OPERATION_NOT_FOUND}, {@code TARGET_REVISION_CONFLICT}, the code of the queue limit that is reached (also when the room is
     *     gone at the moment of the write), or {@code OPERATION_VERSION_CONFLICT} when another writer took the place in the queue (retryable and not attempted: the operation
     *     stays pending, the owner may press the button again); a version conflict of the write itself (the operation was changed meanwhile, for example denied at the same
     *     time) keeps the default of the code: not retryable. After the audit of the queueing became durable a failed write ends its lines with {@code not-stored}.
     * @throws DispatchRefusedException a start guard refused, or the audit failed
     */
    public Operation approve(OperationId id) {
        StartAuthority authority = new StartAuthority.Owner();
        record ApproveSnapshot(Supplier<Optional<Operation>> fetchedOperation, MaintenanceState maintenance) {
        }
        ApproveSnapshot snapshot = Objects.requireNonNull(readTx.execute(status -> new ApproveSnapshot(journal.fetch(id), maintenance.state())), "snapshot");
        Operation operation = snapshot.fetchedOperation().get().orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        ResolvedTarget target = targets.requireAt(operation.targetId(), operation.targetRevision());
        Instant now = clock.instant();
        if (approvalPolicy.checkStart(operation, authority, snapshot.maintenance(), now) instanceof StartDecision.Refused refused) {
            throw new DispatchRefusedException(refused.failure());
        }
        judge.checkBeforeOwnerApprove(operation, target);
        readTx.executeWithoutResult(status -> requireRoomInQueue(operation.targetId()));
        audit.appendBefore(DispatchStage.START_AUDIT, new AuditEvent(AuditAction.EXECUTION_QUEUED, id, "authority " + authority.mode().wire()));
        Operation stored;
        try {
            stored = Objects.requireNonNull(writeTx.execute(status -> journal.save(operation.enqueue(authority, now), operation.version(),
                () -> requireRoomInQueue(operation.targetId()))), "stored");
        } catch (RuntimeException e) {
            endAuditLines(DispatchStage.START_AUDIT, id, e);
            throw e;
        }
        writes.announce(stored);
        return stored;
    }

    /** The owner refuses a pending operation; nothing ran. Any other state is refused at {@code REQUEST_STATE}: a queued operation is cancelled, not denied. */
    public Operation deny(OperationId id) {
        Operation operation = Objects.requireNonNull(readTx.execute(status -> journal.fetch(id)), "fetched").get()
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        if (operation.state() != OperationState.PENDING) {
            throw new DispatchRefusedException(DispatchFailure.refused(DispatchReason.REQUEST_STATE, DispatchStage.REQUEST_STATE));
        }
        Operation stored = writes.store(operation.deny(clock.instant()), operation.version());
        outcomes.recordOutcome(stored);
        return stored;
    }
}
