package io.github.jaeseongs95.opermand.client.autostart;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;

/**
 * Default {@link CommandRunner} executing OS service, token-helper, and host-wake commands with
 * concurrent bounded stdout/stderr draining (preventing pipe deadlocks) and sensitive environment scrubbing.
 */
public final class ProcessCommandRunner implements CommandRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessCommandRunner.class);
    private static final long TIMEOUT_SECONDS = 15L;
    private static final int MAX_CAPTURE_BYTES = 1_048_576;

    /**
     * Sensitive environment variable names (upper-cased for Windows case-insensitivity) that must never
     * leak into unrelated child processes unless explicitly preserved for a trusted host binary.
     */
    private static final Set<String> SCRUBBED_ENV_KEYS = Set.of(
        "BRIDGE_ADMIN_TOKEN",
        "BRIDGE_OPERATOR_TOKEN",
        "BRIDGE_VIEWER_TOKEN",
        "BRIDGE_MCP_TOKEN",
        "BRIDGE_MCP_AGENT_TOKENS",
        "OPERMAND_DEVICE_TOKEN",
        "BRIDGE_DEVICE_TOKEN",
        "CF_ACCESS_CLIENT_SECRET",
        "ANTIGRAVITY_CSRF_TOKEN",
        "ANTIGRAVITY_LS_ADDRESS",
        "ANTIGRAVITY_SIDECAR_UI_TOKEN",
        "NODE_OPTIONS",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "DYLD_INSERT_LIBRARIES",
        "DYLD_LIBRARY_PATH",
        "ELECTRON_RUN_AS_NODE",
        "GIT_SSH_COMMAND",
        "COMSPEC",
        "PATHEXT",
        "SSL_CERT_FILE",
        "BASH_ENV",
        "ENV"
    );

    private static final List<String> SENSITIVE_ENV_PREFIXES = List.of("OPERMAND_", "BRIDGE_");
    private static final List<String> SENSITIVE_ENV_FRAGMENTS = List.of(
        "TOKEN",
        "SECRET",
        "PASSWORD",
        "PASSWD",
        "CREDENTIAL",
        "COOKIE",
        "PRIVATE",
        "SIGNING",
        "HMAC",
        "AUTH",
        "KEY"
    );

    private final TaskExecutor streamExecutor;
    private final long timeoutMillis;

    public ProcessCommandRunner() {
        this(defaultStreamExecutor(), TIMEOUT_SECONDS * 1_000L);
    }

    public ProcessCommandRunner(TaskExecutor streamExecutor) {
        this(streamExecutor, TIMEOUT_SECONDS * 1_000L);
    }

    ProcessCommandRunner(TaskExecutor streamExecutor, long timeoutMillis) {
        this.streamExecutor = Objects.requireNonNull(streamExecutor, "streamExecutor");
        this.timeoutMillis = timeoutMillis;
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
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        Process process = null;
        CompletableFuture<String> stdoutFuture = null;
        CompletableFuture<String> stderrFuture = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            scrubEnvironment(pb.environment(), preserveEnvKeys);
            process = pb.start();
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
                destroyAndAwaitTermination(process);
                stdoutFuture.cancel(true);
                stderrFuture.cancel(true);
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                throw new CommandTimeoutException("Command timed out after " + timeoutMillis + "ms: " + command.getFirst());
            }
            String stdout = awaitStream(stdoutFuture, "stdout");
            String stderr = awaitStream(stderrFuture, "stderr");
            return new CommandResult(process.exitValue(), stdout, stderr);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed running command: " + command.getFirst(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted running command: " + command.getFirst(), ex);
        } finally {
            if (stdoutFuture != null && !stdoutFuture.isDone()) {
                stdoutFuture.cancel(true);
            }
            if (stderrFuture != null && !stderrFuture.isDone()) {
                stderrFuture.cancel(true);
            }
            if (process != null) {
                if (process.isAlive()) {
                    destroyAndAwaitTermination(process);
                }
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    private static void destroyAndAwaitTermination(Process process) {
        process.destroyForcibly();
        boolean interrupted = Thread.interrupted();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            interrupted = true;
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

    static void scrubEnvironment(Map<String, String> env, Set<String> preserveEnvKeys) {
        Set<String> preservedUpper = preserveEnvKeys.stream()
            .filter(Objects::nonNull)
            .map(k -> k.toUpperCase(Locale.ROOT))
            .collect(java.util.stream.Collectors.toSet());
        env.keySet().removeIf(key -> {
            String upper = key.toUpperCase(Locale.ROOT);
            if (preservedUpper.contains(upper)) {
                return false;
            }
            return SCRUBBED_ENV_KEYS.contains(upper) || isDynamicSensitiveEnvKey(upper);
        });
    }

    private static boolean isDynamicSensitiveEnvKey(String upperKey) {
        if (upperKey.endsWith("_DEVICE_TOKEN") || upperKey.endsWith("_AUTH_TOKEN")) {
            return true;
        }
        for (String prefix : SENSITIVE_ENV_PREFIXES) {
            if (upperKey.startsWith(prefix)) {
                for (String fragment : SENSITIVE_ENV_FRAGMENTS) {
                    if (upperKey.contains(fragment)) {
                        return true;
                    }
                }
            }
        }
        return false;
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
