package io.github.jaeseongs95.opermand.client.autostart;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;

import io.github.jaeseongs95.opermand.client.ClientEnvPolicy;

/**
 * Default {@link CommandRunner} executing OS service, token-helper, and host-wake commands with
 * concurrent bounded stdout/stderr draining (preventing pipe deadlocks) and sensitive environment scrubbing.
 */
public final class ProcessCommandRunner implements CommandRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessCommandRunner.class);
    private static final long TIMEOUT_SECONDS = 15L;
    private static final int MAX_CAPTURE_BYTES = 1_048_576;

    private final TaskExecutor streamExecutor;
    private final long timeoutMillis;
    private final LongConsumer cleanupWaiter;
    private final Consumer<Process> processTerminator;

    public ProcessCommandRunner() {
        this(defaultStreamExecutor(), TIMEOUT_SECONDS * 1_000L, ProcessCommandRunner::defaultCleanupWait, null);
    }

    public ProcessCommandRunner(TaskExecutor streamExecutor) {
        this(streamExecutor, TIMEOUT_SECONDS * 1_000L, ProcessCommandRunner::defaultCleanupWait, null);
    }

    ProcessCommandRunner(TaskExecutor streamExecutor, long timeoutMillis) {
        this(streamExecutor, timeoutMillis, ProcessCommandRunner::defaultCleanupWait, null);
    }

    ProcessCommandRunner(TaskExecutor streamExecutor, long timeoutMillis, LongConsumer cleanupWaiter) {
        this(streamExecutor, timeoutMillis, cleanupWaiter, null);
    }

    ProcessCommandRunner(TaskExecutor streamExecutor, long timeoutMillis, LongConsumer cleanupWaiter, Consumer<Process> processTerminator) {
        this.streamExecutor = Objects.requireNonNull(streamExecutor, "streamExecutor");
        if (timeoutMillis <= 0L) {
            throw new IllegalArgumentException("timeoutMillis must be positive");
        }
        this.timeoutMillis = timeoutMillis;
        this.cleanupWaiter = Objects.requireNonNull(cleanupWaiter, "cleanupWaiter");
        this.processTerminator = processTerminator != null ? processTerminator : this::destroyAndAwaitTermination;
    }

    private static void defaultCleanupWait(long millis) {
        try {
            if (new CountDownLatch(1).await(millis, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Unexpected latch release during process cleanup");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public CommandResult run(List<String> command) {
        return run(command, Set.of());
    }

    /**
     * Runs {@code command} with concurrent stdout/stderr capture and scrubs sensitive env vars except those
     * explicitly listed in {@code preserveEnvKeys} (case-insensitive).
     */
    public CommandResult run(List<String> command, Set<String> preserveEnvKeys) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(preserveEnvKeys, "preserveEnvKeys");
        return runWithEnvScrubber(command, env -> scrubEnvironment(env, preserveEnvKeys));
    }

    @Override
    public CommandResult runForAntigravityWake(List<String> command) {
        Objects.requireNonNull(command, "command");
        return runWithEnvScrubber(command, ProcessCommandRunner::scrubEnvironmentForAntigravityWake);
    }

    private CommandResult runWithEnvScrubber(List<String> command, Consumer<Map<String, String>> envScrubber) {
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        ProcessBuilder pb = new ProcessBuilder(command);
        envScrubber.accept(pb.environment());
        return runStartedProcess(() -> {
            try {
                return pb.start();
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed running command: " + command.getFirst(), ex);
            }
        }, command.getFirst());
    }

    CommandResult runStartedProcess(Supplier<Process> starter, String commandLabel) {
        Process process = null;
        boolean cleanupAttempted = false;
        CompletableFuture<String> stdoutFuture = null;
        CompletableFuture<String> stderrFuture = null;
        try {
            process = starter.get();
            closeQuietly(process.getOutputStream());

            Process started = process;
            stdoutFuture = CompletableFuture.supplyAsync(
                () -> readBoundedUtf8(started.getInputStream()),
                streamExecutor
            );
            stderrFuture = CompletableFuture.supplyAsync(
                () -> readBoundedUtf8(started.getErrorStream()),
                streamExecutor
            );

            boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!finished) {
                processTerminator.accept(process);
                cleanupAttempted = true;
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                stdoutFuture.cancel(true);
                stderrFuture.cancel(true);
                throw new CommandTimeoutException("Command timed out after " + timeoutMillis + "ms: " + commandLabel);
            }
            String stdout = awaitStream(stdoutFuture, "stdout");
            String stderr = awaitStream(stderrFuture, "stderr");
            return new CommandResult(process.exitValue(), stdout, stderr);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted running command: " + commandLabel, ex);
        } finally {
            if (process != null) {
                if (!cleanupAttempted && (process.isAlive() || hasAliveDescendant(process))) {
                    processTerminator.accept(process);
                }
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
            if (stdoutFuture != null && !stdoutFuture.isDone()) {
                stdoutFuture.cancel(true);
            }
            if (stderrFuture != null && !stderrFuture.isDone()) {
                stderrFuture.cancel(true);
            }
        }
    }

    private static boolean hasAliveDescendant(Process process) {
        return process.descendants().anyMatch(ProcessHandle::isAlive);
    }

    private void destroyAndAwaitTermination(Process process) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        Set<ProcessHandle> tracked = new LinkedHashSet<>();
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                List<ProcessHandle> current = process.descendants().toList();
                tracked.addAll(current);
                for (int i = current.size() - 1; i >= 0; i--) {
                    ProcessHandle handle = current.get(i);
                    if (handle.isAlive()) {
                        handle.destroyForcibly();
                    }
                }
                for (ProcessHandle handle : tracked) {
                    if (handle.isAlive()) {
                        handle.destroyForcibly();
                    }
                }
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (process.isAlive() && remainingNanos > 0L) {
                    try {
                        process.waitFor(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                }
                boolean anyTrackedAlive = false;
                for (ProcessHandle handle : tracked) {
                    if (handle.isAlive()) {
                        long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                        if (remMs > 0L) {
                            handle.onExit().orTimeout(Math.min(remMs, 100L), TimeUnit.MILLISECONDS)
                                .exceptionally(ignored -> handle)
                                .join();
                        }
                        if (handle.isAlive()) {
                            anyTrackedAlive = true;
                        }
                    }
                }
                if (!process.isAlive() && !anyTrackedAlive && !hasAliveDescendant(process)) {
                    break;
                }
                if (System.nanoTime() >= deadlineNanos) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    tracked.forEach(h -> {
                        if (h.isAlive()) {
                            h.destroyForcibly();
                        }
                    });
                    if (process.isAlive()) {
                        process.destroyForcibly();
                    }
                    break;
                }
                cleanupWaiter.accept(20L);
                if (Thread.currentThread().isInterrupted()) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ex) {
            LOG.debug("Ignoring child process stream close error", ex);
        }
    }

    @Override
    public long spawnDetached(List<String> command, Path workingDirectory) {
        return spawnDetached(command, workingDirectory, Set.of());
    }

    @Override
    public long spawnDetached(List<String> command, Path workingDirectory, Set<String> preserveEnvKeys) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Objects.requireNonNull(preserveEnvKeys, "preserveEnvKeys");
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            scrubEnvironment(pb.environment(), preserveEnvKeys);
            pb.directory(workingDirectory.toFile());
            pb.redirectInput(ProcessBuilder.Redirect.from(
                Objects.requireNonNull(ProcessBuilder.Redirect.DISCARD.file(), "ProcessBuilder.Redirect.DISCARD.file()")
            ));
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            return pb.start().pid();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed spawning detached process: " + command.getFirst(), ex);
        }
    }

    /**
     * Returns {@code true} when {@code key} is blank, contains control characters, or identifies a
     * dangerous runtime-injection variable or privileged server secret that must never be preserved
     * into child process environments.
     */
    public static boolean isForbiddenPreservedEnvKey(String key) {
        return ClientEnvPolicy.defaultPolicy().isForbiddenPreservedEnvKey(key);
    }

    static void scrubEnvironment(Map<String, String> env, Set<String> preserveEnvKeys) {
        ClientEnvPolicy.defaultPolicy().scrubEnvironment(env, preserveEnvKeys);
    }

    static void scrubEnvironmentForAntigravityWake(Map<String, String> env) {
        ClientEnvPolicy.defaultPolicy().scrubEnvironmentForAntigravityWake(env);
    }

    static String readBoundedUtf8(InputStream in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream stream = in) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                if (total < MAX_CAPTURE_BYTES) {
                    int keep = Math.min(read, MAX_CAPTURE_BYTES - total);
                    out.write(buf, 0, keep);
                    total += keep;
                }
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOG.warn("Failed reading child process output stream after {} bytes", out.size(), ex);
            throw new UncheckedIOException("Failed reading child process output stream", ex);
        }
    }

    static String awaitStream(CompletableFuture<String> future, String streamName) {
        return awaitStream(future, streamName, 2_000L);
    }

    static String awaitStream(CompletableFuture<String> future, String streamName, long timeoutMs) {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted waiting for child process {} stream", streamName, ex);
            throw new IllegalStateException("Interrupted waiting for child process " + streamName + " stream", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            LOG.warn("Child process {} stream reader failed", streamName, cause);
            if (cause instanceof UncheckedIOException uio) {
                throw uio;
            }
            throw new IllegalStateException("Failed capturing child process " + streamName + " stream", cause);
        } catch (TimeoutException ex) {
            future.cancel(true);
            LOG.warn("Timed out waiting for child process {} stream to close", streamName, ex);
            throw new CommandTimeoutException("Timed out waiting for child process " + streamName + " stream to close", ex);
        }
    }

    private static TaskExecutor defaultStreamExecutor() {
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("opermand-proc-");
        exec.setVirtualThreads(true);
        return exec;
    }
}
