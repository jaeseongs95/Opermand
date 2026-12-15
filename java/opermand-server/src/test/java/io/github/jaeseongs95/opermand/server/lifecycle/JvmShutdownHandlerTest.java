package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Unit and real-JVM subprocess regression tests for {@link JvmShutdownHandler}, verifying that
 * supervised restarts run on a non-daemon thread and exit with the requested exit status rather
 * than letting the JVM terminate with status {@code 0} when context container threads stop.
 */
class JvmShutdownHandlerTest {

    @Test
    @DisplayName("validates constructor arguments")
    void validatesArguments() {
        GenericApplicationContext ctx = new GenericApplicationContext();
        Clock clock = Clock.systemUTC();
        assertThatThrownBy(() -> new JvmShutdownHandler(null, clock, true, 0L, code -> { }))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, null, true, 0L, code -> { }))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, clock, true, -1L, code -> { }))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JvmShutdownHandler(ctx, clock, true, 0L, null))
            .isInstanceOf(NullPointerException.class);
        ctx.close();
    }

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

    @Test
    @DisplayName("when exitJvmOnShutdown is false closes asynchronously off the caller thread without calling jvmExiter")
    void closesAsynchronouslyWithoutJvmExitWhenDisabled() throws Exception {
        GenericApplicationContext ctx = new GenericApplicationContext();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<String> closeThreadName = new AtomicReference<>();
        ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) event -> {
            closeThreadName.set(Thread.currentThread().getName());
            closed.countDown();
        });
        ctx.refresh();
        List<Integer> codes = new CopyOnWriteArrayList<>();
        JvmShutdownHandler handler = new JvmShutdownHandler(ctx, Clock.systemUTC(), false, 15L, codes::add);

        handler.shutdown(0);
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closeThreadName.get()).startsWith(JvmShutdownHandler.THREAD_NAME_PREFIX);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (ctx.isActive() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(ctx.isActive()).isFalse();
        assertThat(codes).isEmpty();
    }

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

    @Test
    @DisplayName("real JVM subprocess exits with code 75 even when main exits and container non-daemon threads stop on close")
    void realJvmSubprocessExitsWithRestartCode75() throws Exception {
        Process process = new ProcessBuilder(
            resolveJavaExecutable().toString(),
            "-cp",
            System.getProperty("java.class.path"),
            SubprocessProbe.class.getName()
        ).redirectErrorStream(true).start();

        try {
            boolean finished = process.waitFor(20, TimeUnit.SECONDS);
            String output = new String(process.getInputStream().readAllBytes());
            assertThat(finished).as("subprocess finished cleanly: %s", output).isTrue();
            assertThat(process.exitValue()).as("subprocess exit code (output=%s)", output).isEqualTo(75);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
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

        public static void main(String[] args) {
            GenericApplicationContext ctx = new GenericApplicationContext();
            AtomicBoolean containerRunning = new AtomicBoolean(true);
            Thread containerThread = new Thread(() -> {
                while (containerRunning.get()) {
                    try {
                        Thread.sleep(10L);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "mock-container");
            containerThread.setDaemon(false);
            ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) event -> containerRunning.set(false));
            ctx.refresh();
            containerThread.start();

            ConfigurableApplicationContext context = ctx;
            ShutdownHandler handler = new JvmShutdownHandler(context, Clock.systemUTC(), true, 50L, System::exit);
            Thread daemonTrigger = new Thread(() -> handler.shutdown(75), "portal-timer-sim");
            daemonTrigger.setDaemon(true);
            daemonTrigger.start();
        }
    }
}
