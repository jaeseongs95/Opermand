package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.classify.CommandClass;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassification;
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
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ReadCommandServiceTest {

    private static final Instant START = Instant.parse("2026-11-17T00:00:00Z");
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final ResolvedTarget TARGET = resolvedTarget();
    private static final OperationId OP_ID = new OperationId("7".repeat(48));

    private OperationIntake intake;
    private OperationsService operations;
    private AtomicReference<Instant> now;
    private AtomicLong nanos;
    private ReadCommandService service;

    @BeforeEach
    void setUp() {
        CurrentTargets targets = mock(CurrentTargets.class);
        intake = mock(OperationIntake.class);
        operations = mock(OperationsService.class);
        now = new AtomicReference<>(START);
        nanos = new AtomicLong(10_000_000_000L);

        TargetPlatform linux = mock(TargetPlatform.class);
        when(linux.os()).thenReturn(TargetOs.LINUX);
        when(linux.classify(any())).thenReturn(CommandClassification.of(CommandClass.READ_ONLY));
        TargetPlatform windows = mock(TargetPlatform.class);
        when(windows.os()).thenReturn(TargetOs.WINDOWS);
        when(windows.classify(any())).thenReturn(CommandClassification.of(CommandClass.READ_ONLY));

        when(targets.require(TARGET_ID)).thenReturn(TARGET);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        service = new ReadCommandService(targets, new TargetPlatformRegistry(List.of(linux, windows)), intake, operations, DIGESTER, mutableClock, nanos::get);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4058")
    @Test
    @DisplayName("run cancels unexpectedly pending read commands, stops waiting when waitLimit elapses, and unwraps runtime vs checked observe failures")
    void runCoversPendingCancelWaitLimitAndObserveErrors() {
        ReadCommandRequest req = new ReadCommandRequest(new RequestKey("read-cmd-key-1234567"), new OwnerId("owner"), TARGET_ID,
            new CommandText("uptime"), new Utf8Text(""), new Utf8Text(""), Duration.ofSeconds(5));
        NewOperation spec = NewOperation.of(DIGESTER, req.key(), req.owner(), TARGET_ID, TARGET.revision(),
            TARGET.target().readProfile(), new CommandInput(req.command(), req.callerContext(), req.displayContext()),
            new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, OP_ID, START, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        Operation queued = pending.enqueue(new StartAuthority.Owner(), START);

        // 1. Unexpected PENDING state -> cancel and refuse
        when(intake.submit(any())).thenReturn(pending);
        assertThatThrownBy(() -> service.run(req))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.READ_COMMAND_NOT_STARTED);
        verify(operations).cancel(OP_ID);

        // 2. Non-terminal after waitLimit expires -> returns current non-terminal operation (unaffected by wall-clock rollback)
        when(intake.submit(any())).thenReturn(queued);
        when(operations.observe(eq(OP_ID), any(), any())).thenAnswer(_ -> {
            now.set(START.minusSeconds(60));
            nanos.addAndGet(Duration.ofSeconds(5).toNanos());
            return CompletableFuture.completedStage(new Observation(queued, true));
        });
        assertThat(service.run(req)).isSameAs(queued);

        // 3. Observe fails with RuntimeException -> unwrapped directly
        now.set(START);
        nanos.set(10_000_000_000L);
        RequestRefusedException runtimeCause = new RequestRefusedException(RequestErrorCode.TARGET_REVISION_CONFLICT);
        when(operations.observe(eq(OP_ID), any(), any())).thenReturn(CompletableFuture.failedStage(runtimeCause));
        assertThatThrownBy(() -> service.run(req)).isSameAs(runtimeCause);

        // 4. Observe fails with checked exception -> rethrows CompletionException
        IOException checkedCause = new IOException("io");
        when(operations.observe(eq(OP_ID), any(), any())).thenReturn(CompletableFuture.failedStage(checkedCause));
        assertThatThrownBy(() -> service.run(req))
            .isInstanceOf(CompletionException.class)
            .hasCause(checkedCause);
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
