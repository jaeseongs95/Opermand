package io.github.jaeseongs95.opermand.app.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The timeline, the cancel, the guard and the sink of an execution (stage 3 design 2.2, 3.3, 3.4). */
@VeridgerKind("UNIT")
class ExecutionSupportTest {

    private static final Instant T0 = Instant.parse("2026-11-12T00:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4072")
    @Test
    @DisplayName("S3-SS-05 a timeline keeps the marks in order, once each, and never lets a mark be earlier than the one before it")
    void timelineIsOrderedAndOnceEach() {
        ExecutionTimeline timeline = ExecutionTimeline.empty().marked(ExecutionPhase.CONNECT_STARTED, T0).marked(ExecutionPhase.CONNECTED, T0.plusMillis(30))
            .marked(ExecutionPhase.CHANNEL_OPENED, T0.plusMillis(30));
        assertThat(timeline.marks()).extracting(PhaseMark::phase).containsExactly(ExecutionPhase.CONNECT_STARTED, ExecutionPhase.CONNECTED, ExecutionPhase.CHANNEL_OPENED);
        assertThatThrownBy(() -> timeline.marked(ExecutionPhase.CONNECTED, T0.plusMillis(40))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> timeline.marked(ExecutionPhase.REQUEST_SENT, T0.plusMillis(29))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExecutionTimeline(List.of(new PhaseMark(ExecutionPhase.CLOSED, T0), new PhaseMark(ExecutionPhase.CLOSED, T0))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4073")
    @Test
    @DisplayName("S3-SS-05 a connection that failed has only its first mark: a phase not reached is absent, not zero")
    void aPhaseNotReachedIsAbsent() {
        ExecutionTimeline failed = ExecutionTimeline.empty().marked(ExecutionPhase.CONNECT_STARTED, T0);
        assertThat(failed.at(ExecutionPhase.CONNECT_STARTED)).contains(T0);
        assertThat(failed.at(ExecutionPhase.REQUEST_SENT)).isEmpty();
        assertThat(ExecutionTimeline.empty().marks()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4074")
    @Test
    @DisplayName("S3-SS-05 the marks of a timeline cannot be changed from outside")
    void timelineMarksAreCopied() {
        List<PhaseMark> source = new ArrayList<>(List.of(new PhaseMark(ExecutionPhase.CONNECT_STARTED, T0)));
        ExecutionTimeline timeline = new ExecutionTimeline(source);
        source.add(new PhaseMark(ExecutionPhase.CLOSED, T0));
        assertThat(timeline.marks()).hasSize(1);
        assertThatThrownBy(() -> timeline.marks().add(new PhaseMark(ExecutionPhase.CLOSED, T0))).isInstanceOf(RuntimeException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4075")
    @Test
    @DisplayName("S3-EX-03 a cancel source reports no request until it is cancelled, wakes a subscriber, and a second cancel changes nothing")
    void cancelSourceWakesSubscribers() {
        CancelSource source = new CancelSource();
        AtomicInteger woken = new AtomicInteger();
        source.whenRequested().thenRun(woken::incrementAndGet);
        assertThat(source.requested()).isFalse();
        assertThat(woken).hasValue(0);
        source.cancel();
        source.cancel();
        assertThat(source.requested()).isTrue();
        assertThat(woken).hasValue(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4076")
    @Test
    @DisplayName("S3-EX-03 a subscriber that comes after the cancel is woken at once, and cannot cancel the source through its stage")
    void aLateSubscriberIsWokenAtOnce() {
        CancelSource source = new CancelSource();
        CompletableFuture<Void> subscriber = source.whenRequested().toCompletableFuture();
        subscriber.cancel(true);
        assertThat(source.requested()).isFalse();
        source.cancel();
        assertThat(source.whenRequested().toCompletableFuture()).isCompleted();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4077")
    @Test
    @DisplayName("default CancelToken.onCancel bounds CompletableFuture dependents, detaches closed listeners, and fires active ones once")
    void defaultOnCancelBoundsDependentsAndDetachesListeners() {
        CompletableFuture<Void> shared = new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicBoolean flag = new java.util.concurrent.atomic.AtomicBoolean();
        CancelToken custom = new CancelToken() {
            @Override
            public boolean requested() {
                return flag.get();
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> whenRequested() {
                return shared;
            }
        };

        for (int i = 0; i < 5000; i++) {
            try (CancelToken.Registration reg = custom.onCancel(() -> { })) {
                assertThat(reg).isNotNull();
            }
        }
        assertThat(shared.getNumberOfDependents()).isEqualTo(1);

        AtomicInteger closedFired = new AtomicInteger();
        AtomicInteger activeFired = new AtomicInteger();
        CancelToken.Registration removed = custom.onCancel(closedFired::incrementAndGet);
        CancelToken.Registration active = custom.onCancel(activeFired::incrementAndGet);
        removed.close();

        flag.set(true);
        shared.complete(null);
        active.close();

        assertThat(closedFired).hasValue(0);
        assertThat(activeFired).hasValue(1);
        assertThat(shared.getNumberOfDependents()).isZero();

        AtomicInteger lateFired = new AtomicInteger();
        custom.onCancel(lateFired::incrementAndGet).close();
        assertThat(lateFired).hasValue(1);
        assertThat(shared.getNumberOfDependents()).isZero();

        // Suppressed exception aggregation when two active listeners throw on completion
        List<Runnable> syncCallbacks = new ArrayList<>();
        CancelToken failingCustom = new CancelToken() {
            @Override
            public boolean requested() {
                return false;
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> whenRequested() {
                return new CompletableFuture<>() {
                    @Override
                    public @NonNull CompletableFuture<Void> thenRun(@NonNull Runnable action) {
                        syncCallbacks.add(action);
                        return this;
                    }
                };
            }
        };
        AtomicInteger thirdFired = new AtomicInteger();
        try (
            CancelToken.Registration _ = failingCustom.onCancel(() -> { throw new IllegalStateException("first"); });
            CancelToken.Registration _ = failingCustom.onCancel(() -> { throw new IllegalStateException("second"); });
            CancelToken.Registration _ = failingCustom.onCancel(thirdFired::incrementAndGet)
        ) {
            assertThat(syncCallbacks).hasSize(1);
            assertThatThrownBy(() -> syncCallbacks.getFirst().run())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("first")
                .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
        }
        assertThat(thirdFired).hasValue(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4078")
    @Test
    @DisplayName("S3-SS-09 the guard of the execution control is called by the adapter and its refusal is an exception that passes")
    void theGuardRefusesByException() {
        AtomicInteger calls = new AtomicInteger();
        ExecutionControl allowing = new ExecutionControl(new CancelSource(), calls::incrementAndGet);
        allowing.guard().beforeDispatch();
        assertThat(calls).hasValue(1);
        ExecutionControl refusing = new ExecutionControl(new CancelSource(), () -> {
            throw new IllegalStateException("refused");
        });
        assertThatThrownBy(() -> refusing.guard().beforeDispatch()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ExecutionControl(null, calls::incrementAndGet)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ExecutionControl(new CancelSource(), null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4079")
    @Test
    @DisplayName("S3-EX-05 a sink answers accepted or failed with its cause, and a failed result needs a cause")
    void sinkResultsAreClosed() {
        OutputSink sink = frame -> frame.data().length > 0 ? new SinkResult.Accepted() : new SinkResult.Failed(new IllegalStateException("empty"));
        assertThat(sink.accept(new StreamFrame(StreamKind.STDOUT, new byte[] {1}))).isInstanceOf(SinkResult.Accepted.class);
        SinkResult failed = sink.accept(new StreamFrame(StreamKind.STDERR, new byte[0]));
        assertThat(describe(failed)).isEqualTo("failed: empty");
        assertThatThrownBy(() -> new SinkResult.Failed(null)).isInstanceOf(NullPointerException.class);
    }

    private static String describe(SinkResult result) {
        return switch (result) {
            case SinkResult.Accepted _ -> "accepted";
            case SinkResult.Failed failed -> "failed: " + failed.cause().getMessage();
        };
    }
}
