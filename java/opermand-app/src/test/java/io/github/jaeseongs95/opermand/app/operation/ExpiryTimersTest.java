package io.github.jaeseongs95.opermand.app.operation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;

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
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ExpiryTimersTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4049")
    @Test
    @DisplayName("re-arming supersedes previous timer and cancel clears active timer")
    void rearmCancelsPreviousAndExplicitCancelClearsTimer() {
        TaskScheduler scheduler = mock(TaskScheduler.class);
        OperationExpiry expiry = mock(OperationExpiry.class);
        ScheduledFuture<?> f1 = mock();
        ScheduledFuture<?> f2 = mock();
        List<Runnable> capturedTasks = new ArrayList<>();
        when(scheduler.schedule(any(Runnable.class), any(Instant.class)))
            .thenAnswer(inv -> {
                capturedTasks.add(inv.getArgument(0));
                return f1;
            })
            .thenAnswer(inv -> {
                capturedTasks.add(inv.getArgument(0));
                return f2;
            });

        ExpiryTimers timers = new ExpiryTimers(scheduler, expiry);
        NewOperation spec = NewOperation.of(
            new Sha256Digester(),
            new RequestKey("expiry-timer-req-0001"),
            new OwnerId("owner"),
            new TargetId("t1"),
            TargetRevision.of("a".repeat(64)),
            new io.github.jaeseongs95.opermand.domain.target.ProfileAlias("rw"),
            new CommandInput(new CommandText("echo ok"), new Utf8Text("caller"), new Utf8Text("display")),
            new ConflictKey.None(),
            new Deadline.At(T0.plusSeconds(60))
        );
        Operation pending = Operation.admit(spec, new OperationId("b".repeat(48)), T0,
            Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.COMMAND, 0L));
        timers.arm(pending);

        Operation queued = pending.enqueue(new StartAuthority.Owner(), T0.plusSeconds(1));
        timers.arm(queued);
        verify(f1).cancel(false);

        // Late invocation of the superseded first callback must not remove the newly armed timer slot
        capturedTasks.getFirst().run();
        verify(expiry).expireIfDue(queued.id());
        verify(f2, never()).cancel(false);

        timers.cancel(queued.id());
        verify(f2).cancel(false);

        // Second deadline runnable also invokes expiry cleanly when fired
        capturedTasks.get(1).run();
        verify(expiry, times(2)).expireIfDue(queued.id());
    }
}
