package io.github.jaeseongs95.opermand.app.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.TerminalNotifier;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.ReapPermission;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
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
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class SettlementRecoveryTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:05:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final ArtifactId ART_ID = new ArtifactId("a".repeat(48));
    private static final OperationId OP_ID = new OperationId("8".repeat(48));

    private ArtifactRegistry registry;
    private OperationJournal journal;
    private TerminalNotifier terminal;
    private ReapGate gate;
    private SettlementRecovery recovery;

    @BeforeEach
    void setUp() {
        StagedFileService staged = mock(StagedFileService.class);
        registry = mock(ArtifactRegistry.class);
        journal = mock(OperationJournal.class);
        terminal = mock(TerminalNotifier.class);
        gate = mock(ReapGate.class);
        recovery = new SettlementRecovery(staged, registry, journal, terminal, gate, CLOCK);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4070")
    @Test
    @DisplayName("sweep skips when suspended, handles pinned unsubmitted artifacts, scheduled sweep grace period, and listener failures")
    void sweepCoversSuspendedPinnedUnsubmittedScheduleAndListenerFailure() {
        when(gate.permission()).thenReturn(new ReapPermission.Suspended(ReapPermission.SuspendReason.MAINTENANCE));
        assertThat(recovery.sweep(NOW)).isZero();
        verify(registry, never()).holding();

        when(gate.permission()).thenReturn(new ReapPermission.Allowed());
        ArtifactRecord pinnedUnsubmitted = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("x.bin"), 1L, new ArtifactOrigin.Transfer(),
                new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.PINNED, Duration.ofMinutes(15)),
            ArtifactState.READY, 1L, 1, new ContentDigest.Sealed(DIGESTER.digestUtf8("x")),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(),
            1L, NOW.minusSeconds(300), NOW.plusSeconds(300));
        ArtifactRecord pinnedSubmitted = new ArtifactRecord(new ArtifactId("b".repeat(48)), pinnedUnsubmitted.spec(),
            ArtifactState.READY, 1L, 1, new ContentDigest.Sealed(DIGESTER.digestUtf8("x")),
            new ArtifactSubmission.SubmittedAs(OP_ID), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(),
            1L, NOW.minusSeconds(300), NOW.plusSeconds(300));

        when(registry.holding()).thenReturn(List.of(pinnedUnsubmitted, pinnedSubmitted));

        Instant completedAt = NOW.minusSeconds(120);
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("sr-key-1234567890123"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation ended = Operation.admit(spec, OP_ID, completedAt, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L))
            .enqueue(new StartAuthority.Owner(), completedAt)
            .claim(completedAt)
            .markRunning(completedAt)
            .settle(ExecutionOutcome.exited(0, List.of()), completedAt);

        when(journal.find(OP_ID)).thenReturn(Optional.of(ended));
        recovery.sweepOnSchedule();
        verify(terminal).ended(ended);

        doThrow(new IllegalStateException("listener failed")).when(terminal).ended(ended);
        assertThat(recovery.sweep(NOW)).isZero();
    }
}
