package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.app.attachment.PreparedOperationAttachments;
import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.approval.MaintenanceState;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OperationIntakeTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final ResolvedTarget TARGET = resolvedTarget();
    private static final OperationId OP_ID = new OperationId("4".repeat(48));

    private OperationJournal journal;
    private OperationQueueView queueView;
    private MaintenanceView maintenance;
    private CurrentTargets targets;
    private ApprovalPolicy approvalPolicy;
    private ApprovalJudge judge;
    private OperationIdGenerator ids;
    private OperationScheduler scheduler;
    private AdmissionGate gate;
    private AuditGate audit;
    private OutcomeAudit outcomes;
    private OperationWrites writes;
    private OperationAttachmentPreparer attachments;
    private OperationIntake intake;

    @BeforeEach
    void setUp() {
        journal = mock(OperationJournal.class);
        queueView = mock(OperationQueueView.class);
        maintenance = mock(MaintenanceView.class);
        targets = mock(CurrentTargets.class);
        approvalPolicy = new ApprovalPolicy(new Capacity(100));
        judge = mock(ApprovalJudge.class);
        ids = new OperationIdGenerator(new java.util.random.RandomGenerator() {
            @Override
            public long nextLong() {
                return 0L;
            }

            @Override
            public void nextBytes(byte[] bytes) {
                java.util.Arrays.fill(bytes, (byte) 0x44);
            }
        });
        scheduler = new OperationScheduler();
        gate = new AdmissionGate();
        audit = mock(AuditGate.class);
        outcomes = mock(OutcomeAudit.class);
        writes = mock(OperationWrites.class);
        attachments = mock(OperationAttachmentPreparer.class);

        when(targets.requireAt(TARGET_ID, TARGET.revision())).thenReturn(TARGET);
        when(maintenance.state()).thenReturn(new MaintenanceState.Open());
        when(queueView.counts()).thenReturn(new StateCounts(java.util.Map.of()));
        when(attachments.prepareInput(any())).thenReturn(PreparedOperationAttachments.empty());

        intake = new OperationIntake(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler,
            ConcurrencyLimits.defaults(), gate, audit, outcomes, writes, attachments, IntakeRateLimiter.unlimited(CLOCK), CLOCK, noOpTxManager());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4051")
    @Test
    @DisplayName("14-arg constructor delegates cleanly and submits an operation")
    void fourteenArgConstructorSubmitsOperation() {
        NewOperation spec = commandSpec("intake-14arg-key-1234", "echo 1");
        Admission review = Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L);
        Operation pending = Operation.admit(spec, OP_ID, NOW, review);

        when(journal.fetchByRequestKey(spec.requestKey())).thenReturn(Optional::empty);
        when(judge.judge(spec, TARGET)).thenReturn(review);
        when(journal.acceptDeferred(eq(spec), eq(review), eq(OP_ID), eq(NOW), any(), any())).thenReturn(() -> new JournalInsert.Inserted(pending));

        OperationIntake simple = new OperationIntake(journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler,
            ConcurrencyLimits.defaults(), gate, audit, outcomes, writes, CLOCK);
        assertThat(simple.submit(spec)).isSameAs(pending);
        verify(writes).announce(pending);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4052")
    @Test
    @DisplayName("submit ends audit lines and attaches suppressed exception when prepareInput fails and NOT_STORED audit also fails")
    void submitHandlesPrepareInputFailureAndNotStoredAuditFailure() {
        NewOperation spec = commandSpec("intake-prep-fail-1234", "echo prep");
        Admission review = Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L);

        when(journal.fetchByRequestKey(spec.requestKey())).thenReturn(Optional::empty);
        when(judge.judge(spec, TARGET)).thenReturn(review);
        RuntimeException prepFail = new IllegalStateException("encryption failed");
        when(attachments.prepareInput(spec.input())).thenThrow(prepFail);

        DispatchRefusedException auditFail = new DispatchRefusedException(DispatchFailure.refused(DispatchReason.AUDIT_FAILED, DispatchStage.DECISION_AUDIT));
        doNothing().doThrow(auditFail).when(audit).appendBefore(eq(DispatchStage.DECISION_AUDIT), any(AuditEvent.class));

        assertThatThrownBy(() -> intake.submit(spec))
            .isSameAs(prepFail)
            .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(auditFail));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4053")
    @Test
    @DisplayName("submit handles DuplicateKeyException by resolving absent winner, contract conflict, and idempotent matching winner")
    void submitHandlesDuplicateKeyExceptionResolutionPaths() {
        NewOperation spec = commandSpec("intake-dup-key-123456", "echo first");
        NewOperation differentSpec = commandSpec("intake-dup-key-123456", "echo different");
        Admission review = Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L);
        Operation sameWinner = Operation.admit(spec, OP_ID, NOW, review);
        Operation differentWinner = Operation.admit(differentSpec, OP_ID, NOW, review);

        when(judge.judge(spec, TARGET)).thenReturn(review);
        when(journal.acceptDeferred(eq(spec), eq(review), eq(OP_ID), eq(NOW), any(), any())).thenThrow(new DuplicateKeyException("dup"));

        // 1. Winner vanished / ready_sequence collision -> OPERATION_VERSION_CONFLICT
        when(journal.fetchByRequestKey(spec.requestKey())).thenReturn(Optional::empty).thenReturn(Optional::empty);
        assertThatThrownBy(() -> intake.submit(spec))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(OperationErrorCode.OPERATION_VERSION_CONFLICT);

        // 2. Winner has different contract -> OPERATION_KEY_CONFLICT
        when(journal.fetchByRequestKey(spec.requestKey())).thenReturn(Optional::empty).thenReturn(() -> Optional.of(differentWinner));
        assertThatThrownBy(() -> intake.submit(spec))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // 3. Winner has same contract -> returns existing winner and audits NOT_STORED after
        when(journal.fetchByRequestKey(spec.requestKey())).thenReturn(Optional::empty).thenReturn(() -> Optional.of(sameWinner));
        assertThat(intake.submit(spec)).isSameAs(sameWinner);
        verify(audit).appendAfter(eq(new AuditEvent(AuditAction.NOT_STORED, OP_ID, "not stored: the key was stored by another request")));
    }

    private NewOperation commandSpec(String key, String cmd) {
        return NewOperation.of(DIGESTER, new RequestKey(key), new OwnerId("owner"), TARGET_ID, TARGET.revision(),
            TARGET.target().writeProfile(), new CommandInput(new CommandText(cmd), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
    }

    private static ResolvedTarget resolvedTarget() {
        Target entry = new Target(TARGET_ID, new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("cred"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }

    private static PlatformTransactionManager noOpTxManager() {
        return new PlatformTransactionManager() {
            @Override
            public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(@NonNull TransactionStatus status) {
            }

            @Override
            public void rollback(@NonNull TransactionStatus status) {
            }
        };
    }
}
