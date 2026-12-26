package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit and real-JVM subprocess regression tests for {@link JvmShutdownHandler}, verifying that
 * supervised restarts run on a non-daemon thread and exit with the requested exit status rather
 * than letting the JVM terminate with status {@code 0} when context container threads stop.
 */
@VeridgerKind("UNIT")
class JvmShutdownHandlerTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4286")
    @Test
    @DisplayName("validates constructor arguments")
    void validatesArguments() {
        GenericApplicationContext ctx = new GenericApplicationContext();
        Clock clock = Clock.systemUTC();
        assertThatThrownBy(() -> new JvmShutdownHandler(null, clock, true, 0L, _ -> { }))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, null, true, 0L, _ -> { }))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, clock, true, -1L, _ -> { }))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, clock, true, 0L, null))
            .isInstanceOf(NullPointerException.class);
        ctx.close();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4287")
    @Test
    @DisplayName("runs context close and jvm exit on a non-daemon thread with the exact requested exit status")
    void runsOnNonDaemonThreadAndForwardsExitCode() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.refresh();
        CountDownLatch exited = new CountDownLatch(1);
        AtomicReference<Boolean> daemon = new AtomicReference<>();
        AtomicReference<String> threadName = new AtomicReference<>();
        AtomicReference<Boolean> contextActiveAtExit = new AtomicReference<>();
        List<Integer> codes = new CopyOnWriteArrayList<>();

        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), true, 0L, code -> {
            daemon.set(Thread.currentThread().isDaemon());
            threadName.set(Thread.currentThread().getName());
            contextActiveAtExit.set(ctx.isActive());
            codes.add(code);
            exited.countDown();
        });

        handler.shutdown(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(daemon.get()).isFalse();
        assertThat(threadName.get()).startsWith(JvmShutdownHandler.THREAD_NAME_PREFIX);
        assertThat(contextActiveAtExit.get()).isFalse();
        assertThat(codes).containsExactly(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4288")
    @Test
    @DisplayName("invokes jvm exit once even if shutdown is called repeatedly")
    void isIdempotentAcrossRepeatedCalls() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.refresh();
        CountDownLatch exited = new CountDownLatch(1);
        List<Integer> codes = new CopyOnWriteArrayList<>();

        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), true, 0L, code -> {
            codes.add(code);
            exited.countDown();
        });

        handler.shutdown(75);
        handler.shutdown(0);
        handler.shutdown(78);

        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(codes).containsExactly(75);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4289")
    @Test
    @DisplayName("still passes requested exit code to jvmExiter when context close throws RuntimeException")
    void passesRequestedExitCodeEvenWhenContextCloseFails() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext() {
            @Override
            public void close() {
                throw new IllegalStateException("simulated close failure");
            }
        };
        ctx.refresh();

        CountDownLatch exited = new CountDownLatch(1);
        List<Integer> codes = new CopyOnWriteArrayList<>();
        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), true, 0L, code -> {
            codes.add(code);
            exited.countDown();
        });
        assertThat(handler.isExitJvmOnShutdown()).isTrue();

        handler.shutdown(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(codes).containsExactly(ExitCodeRestartRequester.RESTART_EXIT_STATUS);

        CountDownLatch noExitCloseAttempted = new CountDownLatch(1);
        AtomicReference<Thread> noExitThread = new AtomicReference<>();
        GenericApplicationContext failingNoExitCtx = new GenericApplicationContext() {
            @Override
            public void close() {
                noExitThread.set(Thread.currentThread());
                noExitCloseAttempted.countDown();
                throw new IllegalStateException("simulated close failure without exit");
            }
        };
        failingNoExitCtx.refresh();
        List<Integer> noExitCodes = new CopyOnWriteArrayList<>();
        JvmShutdownHandler noExitHandler = new JvmShutdownHandler(failingNoExitCtx, Clock.systemUTC(), false, 0L, noExitCodes::add);
        assertThat(noExitHandler.isExitJvmOnShutdown()).isFalse();
        noExitHandler.shutdown(0);
        assertThat(noExitCloseAttempted.await(5, TimeUnit.SECONDS)).isTrue();
        noExitThread.get().join(5_000L);
        assertThat(noExitThread.get().isAlive()).isFalse();
        assertThat(noExitCodes).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4290")
    @Test
    @DisplayName("when exitJvmOnShutdown is false closes asynchronously off the caller thread without calling jvmExiter")
    void closesAsynchronouslyWithoutJvmExitWhenDisabled() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<String> closeThreadName = new AtomicReference<>();
        ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) _ -> {
            closeThreadName.set(Thread.currentThread().getName());
            closed.countDown();
        });
        ctx.refresh();
        List<Integer> codes = new CopyOnWriteArrayList<>();
        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), false, 15L, codes::add);

        handler.shutdown(0);
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closeThreadName.get()).startsWith(JvmShutdownHandler.THREAD_NAME_PREFIX);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(ctx.isActive()).isFalse());
        assertThat(codes).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4291")
    @Test
    @DisplayName("executes delayed shutdown on a non-daemon scheduler thread and closes context cleanly")
    void schedulesDelayedShutdownOnNonDaemonThread() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.refresh();

        CountDownLatch exited = new CountDownLatch(1);
        AtomicReference<Boolean> daemon = new AtomicReference<>();
        AtomicReference<String> threadName = new AtomicReference<>();
        List<Integer> codes = new CopyOnWriteArrayList<>();
        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), true, 50L, code -> {
            daemon.set(Thread.currentThread().isDaemon());
            threadName.set(Thread.currentThread().getName());
            codes.add(code);
            exited.countDown();
        });

        handler.shutdown(75);

        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(daemon.get()).isFalse();
        assertThat(threadName.get()).startsWith(JvmShutdownHandler.THREAD_NAME_PREFIX);
        assertThat(ctx.isActive()).isFalse();
        assertThat(codes).containsExactly(75);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4292")
    @Test
    @DisplayName("real JVM subprocess exits with code 75 even when main exits and container non-daemon threads stop on close")
    void realJvmSubprocessExitsWithRestartCode75() throws Exception {
        Process process = new ProcessBuilder(
            resolveJavaExecutable().toString(),
            "-cp",
            System.getProperty("java.class.path"),
            SubprocessProbe.class.getName()
        ).redirectErrorStream(true).start();

        java.util.concurrent.atomic.AtomicReference<String> outputRef = new java.util.concurrent.atomic.AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (java.io.InputStream in = process.getInputStream()) {
                outputRef.set(readBoundedUtf8(in, 64 * 1024));
            } catch (IOException ignored) {
                // Pipe closed during forced termination.
            }
        });
        try {
            boolean finished = process.waitFor(20, TimeUnit.SECONDS);
            drainer.join(2_000L);
            String output = outputRef.get();
            assertThat(finished).as("subprocess finished cleanly: %s", output).isTrue();
            assertThat(process.exitValue()).as("subprocess exit code (output=%s)", output).isEqualTo(75);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            drainer.interrupt();
        }
    }

    private static String readBoundedUtf8(java.io.InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        boolean truncated = false;
        int n;
        while ((n = in.read(chunk)) >= 0) {
            int rem = maxBytes - buf.size();
            if (rem > 0) {
                int copy = Math.min(rem, n);
                buf.write(chunk, 0, copy);
                if (copy < n) {
                    truncated = true;
                }
            } else {
                truncated = true;
            }
        }
        String text = buf.toString(java.nio.charset.StandardCharsets.UTF_8);
        return truncated ? text + "\n<truncated>" : text;
    }

    private static Path resolveJavaExecutable() throws IOException {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve("java.exe");
        if (Files.isRegularFile(exe)) {
            return exe;
        }
        Path unix = bin.resolve("java");
        if (Files.isRegularFile(unix)) {
            return unix;
        }
        throw new IOException("Unable to locate java executable under " + bin);
    }

    /** Subprocess entrypoint reproducing daemon trigger + non-daemon container thread stopping on context close. */
    public static final class SubprocessProbe {

        static void main(String[] args) {
            GenericApplicationContext ctx = new GenericApplicationContext();
            CountDownLatch containerStop = new CountDownLatch(1);
            Thread containerThread = new Thread(() -> {
                try {
                    containerStop.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }, "mock-container");
            containerThread.setDaemon(false);
            ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) _ -> containerStop.countDown());
            ctx.refresh();
            containerThread.start();

            ShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), true, 50L, System::exit);
            Thread daemonTrigger = new Thread(() -> handler.shutdown(75), "portal-timer-sim");
            daemonTrigger.setDaemon(true);
            daemonTrigger.start();
        }
    }
}
