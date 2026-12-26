package io.github.jaeseongs95.opermand.app.execution;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.ApprovalJudge;
import io.github.jaeseongs95.opermand.app.operation.AuditGate;
import io.github.jaeseongs95.opermand.app.operation.MaintenanceView;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.approval.MaintenanceState;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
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
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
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
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DispatchChecksTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final ResolvedTarget TARGET = resolvedTarget();
    private static final OperationId OP_ID = new OperationId("6".repeat(48));

    private OperationJournal journal;
    private TargetSource targets;
    private MaintenanceView maintenance;
    private DispatchChecks checks;

    @BeforeEach
    void setUp() {
        journal = mock(OperationJournal.class);
        targets = mock(TargetSource.class);
        maintenance = mock(MaintenanceView.class);
        ApprovalJudge judge = mock(ApprovalJudge.class);
        AuditGate audit = mock(AuditGate.class);
        OperationEvents events = mock(OperationEvents.class);

        when(maintenance.state()).thenReturn(new MaintenanceState.Open());
        when(targets.lookup(TARGET_ID)).thenReturn(new TargetLookup.Found(TARGET));

        checks = new DispatchChecks(journal, targets, maintenance, new ApprovalPolicy(new Capacity(100)), judge, audit, events, CLOCK);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3973")
    @Test
    @DisplayName("beforeDispatch refuses non-STARTING state, unregistered target, active maintenance, and start persistence errors")
    void beforeDispatchRefusesStateTargetMaintenanceAndPersistenceFailures() {
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("dc-key-1234567890123"), new OwnerId("owner"), TARGET_ID, TARGET.revision(),
            TARGET.target().writeProfile(), new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        Operation queued = Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L))
            .enqueue(new StartAuthority.Owner(), NOW);
        Operation starting = queued.claim(NOW);

        // 1. Not STARTING
        when(journal.find(OP_ID)).thenReturn(Optional.of(queued));
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.REQUEST_STATE);

        // 2. Target not registered
        when(journal.find(OP_ID)).thenReturn(Optional.of(starting));
        when(targets.lookup(TARGET_ID)).thenReturn(new TargetLookup.NotRegistered(TARGET_ID));
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.TARGET_CHANGED);

        // 3. Maintenance reserved -> approvalPolicy.checkDispatch refuses
        when(targets.lookup(TARGET_ID)).thenReturn(new TargetLookup.Found(TARGET));
        when(maintenance.state()).thenReturn(new MaintenanceState.Reserved());
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.MAINTENANCE);

        // 4. journal.save version conflict -> REQUEST_STATE
        when(maintenance.state()).thenReturn(new MaintenanceState.Open());
        org.mockito.Mockito.doThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT))
            .when(journal).save(any(), eq(starting.version()));
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.REQUEST_STATE);

        // 5. journal.save other RequestRefusedException -> START_PERSISTENCE / PERSISTENCE_FAILED
        org.mockito.Mockito.doThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE))
            .when(journal).save(any(), eq(starting.version()));
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .satisfies(e -> {
                DispatchRefusedException ref = (DispatchRefusedException) e;
                org.assertj.core.api.Assertions.assertThat(ref.failure().stage()).isEqualTo(DispatchStage.START_PERSISTENCE);
                org.assertj.core.api.Assertions.assertThat(ref.failure().reason()).isEqualTo(DispatchReason.PERSISTENCE_FAILED);
            });

        // 6. journal.save RuntimeException -> START_PERSISTENCE / PERSISTENCE_FAILED
        org.mockito.Mockito.doThrow(new IllegalStateException("db broken"))
            .when(journal).save(any(), eq(starting.version()));
        assertThatThrownBy(() -> checks.beforeDispatch(OP_ID))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.PERSISTENCE_FAILED);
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
}
