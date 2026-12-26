package io.github.jaeseongs95.opermand.ssh.exec;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jspecify.annotations.NonNull;
import org.slf4j.LoggerFactory;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The pump of one output stream and what the outcome says of a stream that was not read to its end: an {@code IOException} of the read used to
 * be swallowed and the capture and the outcome were the same as for a stream that ended normally.
 */
@VeridgerKind("UNIT")
@Timeout(60)
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class OutputPumpTest {

    /** A stream that gives {@code first} bytes and then fails with an I/O error, as a channel does that ends abnormally. */
    private static final class FailingStream extends InputStream {
        private final byte[] first;
        private int position;

        FailingStream(byte[] first) {
            this.first = first;
        }

        @Override
        public int read() {
            throw new UnsupportedOperationException("the pump reads blocks");
        }

        @Override
        public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
            if (position >= first.length) {
                throw new IOException("injected: the channel ended abnormally");
            }
            int count = Math.min(length, first.length - position);
            System.arraycopy(first, position, buffer, offset, count);
            position += count;
            return count;
        }
    }

    private static OutputPump pumpOf(InputStream stream, AtomicLong accepted) {
        OutputPump pump = new OutputPump(StreamKind.STDOUT, stream, frame -> {
            accepted.addAndGet(frame.data().length);
            return new SinkResult.Accepted();
        }, 1_000_000);
        pump.start(Runnable::run);
        return pump;
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4185")
    @Test
    @DisplayName("a stream that fails while it is read is done, says that it was not read to its end, and keeps what arrived before the failure")
    void aFailingReadIsKnown() {
        AtomicLong accepted = new AtomicLong();

        OutputPump pump = pumpOf(new FailingStream("partial".getBytes(java.nio.charset.StandardCharsets.UTF_8)), accepted);

        assertThat(pump.done()).isCompleted();
        assertThat(pump.readFailed()).isTrue();
        assertThat(pump.sinkFailed()).as("the sink did not fail: the read did").isFalse();
        assertThat(accepted.get()).isEqualTo("partial".length());
        assertThat(pump.capture()).isEqualTo(new StreamCapture.Captured(7, 7, 7, Truncation.COMPLETE));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4186")
    @Test
    @DisplayName("a stream that ends at its end is not a failed read: the capture of a normal end is unchanged")
    void aNormalEndIsNotAFailure() {
        AtomicLong accepted = new AtomicLong();

        OutputPump pump = pumpOf(new ByteArrayInputStream(new byte[100]), accepted);

        assertThat(pump.done()).isCompleted();
        assertThat(pump.readFailed()).isFalse();
        assertThat(accepted.get()).isEqualTo(100);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4187")
    @Test
    @DisplayName("an executor that refuses to read a stream leaves a pump that is done and says that the stream was not read, not one that saw an empty stream")
    void aRefusedReaderIsNotAnEmptyStream() {
        OutputPump pump = new OutputPump(StreamKind.STDERR, new ByteArrayInputStream(new byte[10]), frame -> new SinkResult.Accepted(), 1000);

        pump.start(task -> {
            throw new java.util.concurrent.RejectedExecutionException("injected: the executor is full");
        });

        assertThat(pump.done()).isCompleted();
        assertThat(pump.readFailed()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4188")
    @Test
    @DisplayName("an execution whose command exited and whose output was not read to its end is PARTIAL with a text that says so, never COMPLETE")
    void anOutcomeWithAnUnreadEndIsPartial() {
        StreamCapture captured = new StreamCapture.Captured(7, 7, 7, Truncation.COMPLETE);
        ExecOutcomes outcomes = new ExecOutcomes();
        ExecOutcomes.Facts normal = new ExecOutcomes.Facts(new ExitStatus.Exited(0), StopReason.NONE, true, true, false, SignalDelivery.NOT_SENT, captured, captured, false,
            Duration.ofSeconds(30), false);
        ExecOutcomes.Facts unread = new ExecOutcomes.Facts(new ExitStatus.Exited(0), StopReason.NONE, true, false, true, SignalDelivery.NOT_SENT, captured, captured, false,
            Duration.ofSeconds(30), false);

        ExecutionOutcome complete = outcomes.afterDispatch(normal);
        ExecutionOutcome partial = outcomes.afterDispatch(unread);

        assertThat(complete.outputState()).isEqualTo(OutputState.COMPLETE);
        assertThat(complete.texts()).doesNotContain("The output was not read to its end.");
        assertThat(partial.outputState()).isEqualTo(OutputState.PARTIAL);
        assertThat(partial.texts()).contains("The output was not read to its end.");
        assertThat(partial.capture()).isEqualTo(CaptureState.OK);
        assertThat(partial.cleanup()).isEqualTo(CleanupState.COMPLETE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4189")
    @Test
    @DisplayName("a sink that throws a runtime exception or returns Failed marks sinkFailed, drains remaining bytes, and logs WARN with stream kind and cause")
    void sinkRuntimeFailureAndReturnedFailureAreLoggedWithCause() {
        Logger logger = (Logger) LoggerFactory.getLogger(OutputPump.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // 1. Sink throws RuntimeException on the first chunk; subsequent chunks are drained without re-invoking sink
            AtomicInteger runtimeCalls = new AtomicInteger();
            byte[] stdoutBytes = "first-chunk-second-chunk".getBytes(StandardCharsets.UTF_8);
            OutputPump throwingPump = new OutputPump(StreamKind.STDOUT, new ByteArrayInputStream(stdoutBytes), frame -> {
                runtimeCalls.incrementAndGet();
                throw new IllegalStateException("sink storage failure");
            }, 1_000_000);
            throwingPump.start(Runnable::run);

            assertThat(throwingPump.done()).isCompleted();
            assertThat(throwingPump.sinkFailed()).isTrue();
            assertThat(throwingPump.readFailed()).isFalse();
            assertThat(runtimeCalls.get()).isEqualTo(1);
            assertThat(throwingPump.capture()).isEqualTo(new StreamCapture.Captured(stdoutBytes.length, 0, 0, Truncation.COMPLETE));

            // 2. Sink returns SinkResult.Failed(cause)
            byte[] stderrBytes = "err-payload".getBytes(StandardCharsets.UTF_8);
            OutputPump failedResultPump = new OutputPump(StreamKind.STDERR, new ByteArrayInputStream(stderrBytes),
                frame -> new SinkResult.Failed(new IOException("sink disk full")), 1_000_000);
            failedResultPump.start(Runnable::run);

            assertThat(failedResultPump.done()).isCompleted();
            assertThat(failedResultPump.sinkFailed()).isTrue();
            assertThat(failedResultPump.readFailed()).isFalse();
            assertThat(failedResultPump.capture()).isEqualTo(new StreamCapture.Captured(stderrBytes.length, 0, 0, Truncation.COMPLETE));

            List<ILoggingEvent> warns = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(2);
            assertThat(warns.getFirst().getFormattedMessage()).contains("STDOUT");
            assertThat(warns.getFirst().getThrowableProxy()).isNotNull();
            assertThat(warns.getFirst().getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
            assertThat(warns.getFirst().getThrowableProxy().getMessage()).isEqualTo("sink storage failure");
            assertThat(warns.get(1).getFormattedMessage()).contains("STDERR");
            assertThat(warns.get(1).getThrowableProxy()).isNotNull();
            assertThat(warns.get(1).getThrowableProxy().getClassName()).isEqualTo(IOException.class.getName());
            assertThat(warns.get(1).getThrowableProxy().getMessage()).isEqualTo("sink disk full");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
