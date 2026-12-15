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
     * Minimal OS and non-secret runtime environment allowlist preserved by default for child processes.
     * Everything outside this allowlist (and outside {@link #ALLOWED_BASE_ENV_PREFIXES}) is stripped
     * unless explicitly requested via {@code preserveEnvKeys} and not forbidden.
     */
    private static final Set<String> ALLOWED_BASE_ENV_KEYS = Set.of(
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "SYSTEMROOT",
        "WINDIR",
        "SYSTEMDRIVE",
        "TEMP",
        "TMP",
        "TMPDIR",
        "LOCALAPPDATA",
        "APPDATA",
        "PROGRAMDATA",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
        "COMMONPROGRAMFILES",
        "NUMBER_OF_PROCESSORS",
        "PROCESSOR_ARCHITECTURE",
        "OS",
        "COMPUTERNAME",
        "USERNAME",
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "DBUS_SESSION_BUS_ADDRESS",
        "LANG",
        "TZ",
        "TERM",
        "OPERMAND_STATE_DIR",
        "OPERMAND_CLIENT_INBOX",
        "OPERMAND_WATCH_CONFIG",
        "OPERMAND_CLIENT_JAR",
        "OPERMAND_CLOUDFLARED",
        "PORTAL_CLOUDFLARED",
        "BRIDGE_ORIGIN",
        "CF_ACCESS_CLIENT_ID"
    );

    private static final List<String> ALLOWED_BASE_ENV_PREFIXES = List.of("LC_", "XDG_");

    /**
     * Interpreter/loader injection variables and privileged server tokens that are unconditionally
     * removed from child environments and can never be re-enabled through {@code preserveEnvKeys}.
     */
    private static final Set<String> FORBIDDEN_PRESERVED_ENV_KEYS = Set.of(
        "BRIDGE_ADMIN_TOKEN",
        "BRIDGE_OPERATOR_TOKEN",
        "BRIDGE_VIEWER_TOKEN",
        "BRIDGE_MCP_TOKEN",
        "BRIDGE_MCP_AGENT_TOKENS",
        "NODE_OPTIONS",
        "NODE_EXTRA_CA_CERTS",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "JAVA_OPTS",
        "IBM_JAVA_OPTIONS",
        "ELECTRON_RUN_AS_NODE",
        "GIT_SSH_COMMAND",
        "GIT_EXEC_PATH",
        "GIT_TEMPLATE_DIR",
        "GIT_PROXY_COMMAND",
        "GIT_ASKPASS",
        "SSH_ASKPASS",
        "COMSPEC",
        "PATHEXT",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "CURL_CA_BUNDLE",
        "REQUESTS_CA_BUNDLE",
        "BASH_ENV",
        "ENV",
        "PROMPT_COMMAND",
        "IFS",
        "CDPATH",
        "ZDOTDIR",
        "FPATH"
    );

    private static final List<String> FORBIDDEN_PRESERVED_ENV_PREFIXES = List.of(
        "LD_",
        "DYLD_",
        "PERL",
        "PYTHON",
        "RUBY",
        "BASH_FUNC_"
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
                if (process.isAlive() || hasAliveDescendant(process)) {
                    destroyAndAwaitTermination(process);
                }
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    private static boolean hasAliveDescendant(Process process) {
        return process.descendants().anyMatch(ProcessHandle::isAlive);
    }

    private static void destroyAndAwaitTermination(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        for (int i = descendants.size() - 1; i >= 0; i--) {
            descendants.get(i).destroyForcibly();
        }
        process.destroyForcibly();
        boolean interrupted = Thread.interrupted();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            for (ProcessHandle handle : descendants) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (handle.isAlive() && remainingMs > 0L) {
                    handle.onExit().orTimeout(remainingMs, TimeUnit.MILLISECONDS).exceptionally(ignored -> handle).join();
                }
            }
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

    /**
     * Returns {@code true} when {@code key} is blank or identifies a dangerous runtime-injection variable
     * or privileged server token that must never be preserved into child process environments.
     */
    public static boolean isForbiddenPreservedEnvKey(String key) {
        if (key == null) {
            return true;
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (FORBIDDEN_PRESERVED_ENV_KEYS.contains(upper)) {
            return true;
        }
        for (String prefix : FORBIDDEN_PRESERVED_ENV_PREFIXES) {
            if (upper.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    static void scrubEnvironment(Map<String, String> env, Set<String> preserveEnvKeys) {
        Set<String> preservedUpper = new java.util.HashSet<>();
        for (String rawKey : preserveEnvKeys) {
            if (rawKey == null || rawKey.isBlank()) {
                continue;
            }
            String upper = rawKey.trim().toUpperCase(Locale.ROOT);
            if (!isForbiddenPreservedEnvKey(upper)) {
                preservedUpper.add(upper);
            }
        }
        env.keySet().removeIf(key -> {
            String upper = key.toUpperCase(Locale.ROOT);
            if (isForbiddenPreservedEnvKey(upper)) {
                return true;
            }
            return !isAllowedBaseEnvKey(upper) && !preservedUpper.contains(upper);
        });
    }

    private static boolean isAllowedBaseEnvKey(String upperKey) {
        if (ALLOWED_BASE_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        for (String prefix : ALLOWED_BASE_ENV_PREFIXES) {
            if (upperKey.startsWith(prefix)) {
                return true;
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
