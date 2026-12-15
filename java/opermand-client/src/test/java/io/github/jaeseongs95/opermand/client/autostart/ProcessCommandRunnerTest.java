package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessCommandRunnerTest {

    @Test
    @DisplayName("executes commands, captures output and non-zero exits, spawns detached processes, and rejects invalid arguments")
    void exercisesProcessExecutionAndErrorHandling(@TempDir Path workDir) {
        ProcessCommandRunner runner = new ProcessCommandRunner();
        String javaExe = ProcessHandle.current().info().command().orElseThrow();

        CommandRunner.CommandResult ok = runner.run(List.of(javaExe, "-version"));
        assertThat(ok.exitCode()).isZero();
        assertThat(ok.stderr() + ok.stdout()).containsIgnoringCase("version");

        CommandRunner.CommandResult badFlag = runner.run(List.of(javaExe, "--invalid-opermand-test-flag"));
        assertThat(badFlag.exitCode()).isNotZero();

        long pid = runner.spawnDetached(List.of(javaExe, "-version"), workDir);
        assertThat(pid).isPositive();
        ProcessHandle.of(pid).ifPresent(ph -> ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());

        assertThatThrownBy(() -> runner.run(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.spawnDetached(List.of(), workDir)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(List.of("nonexistent-opermand-binary-9e8d7c6b")))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> runner.spawnDetached(List.of("nonexistent-opermand-binary-9e8d7c6b"), workDir))
            .isInstanceOf(UncheckedIOException.class);
    }

    @Test
    @DisplayName("scrubEnvironment preserves only explicitly requested client auth keys while removing other sensitive variables")
    void scrubEnvironmentPreservesExplicitDaemonKeysAndScrubsOthers(@TempDir Path workDir) {
        java.util.Map<String, String> defaultEnv = new java.util.LinkedHashMap<>();
        defaultEnv.put("OPERMAND_DEVICE_TOKEN", "dev-tok");
        defaultEnv.put("BRIDGE_DEVICE_TOKEN", "legacy-dev-tok");
        defaultEnv.put("CF_ACCESS_CLIENT_SECRET", "cf-secret");
        defaultEnv.put("BRIDGE_ADMIN_TOKEN", "admin-tok");
        defaultEnv.put("BRIDGE_MCP_TOKEN", "mcp-tok");
        defaultEnv.put("ANTIGRAVITY_CSRF_TOKEN", "csrf-tok");
        defaultEnv.put("NODE_OPTIONS", "--require=/tmp/x.js");
        defaultEnv.put("JAVA_TOOL_OPTIONS", "-agentlib:jdwp");
        defaultEnv.put("JDK_JAVA_OPTIONS", "-showversion");
        defaultEnv.put("_JAVA_OPTIONS", "-Xmx32m");
        defaultEnv.put("LD_PRELOAD", "/tmp/libx.so");
        defaultEnv.put("LD_LIBRARY_PATH", "/tmp/lib");
        defaultEnv.put("DYLD_INSERT_LIBRARIES", "/tmp/x.dylib");
        defaultEnv.put("DYLD_LIBRARY_PATH", "/tmp/dylib");
        defaultEnv.put("ELECTRON_RUN_AS_NODE", "1");
        defaultEnv.put("GIT_SSH_COMMAND", "ssh -i /tmp/k");
        defaultEnv.put("ComSpec", "C:\\Windows\\System32\\cmd.exe");
        defaultEnv.put("PATHEXT", ".COM;.EXE");
        defaultEnv.put("SSL_CERT_FILE", "/tmp/cert.pem");
        defaultEnv.put("BRIDGE_VIEWER_TOKEN", "viewer-tok");
        defaultEnv.put("OPERMAND_PROD_DEVICE_TOKEN", "prod-route-tok");
        defaultEnv.put("OPERMAND_TEST_DEVICE_TOKEN", "test-route-tok");
        defaultEnv.put("BRIDGE_CUSTOM_TOKEN", "bridge-custom-tok");
        defaultEnv.put("OPERMAND_SIGNING_SECRET", "signing-secret");
        defaultEnv.put("CUSTOM_AUTH_TOKEN", "custom-auth-tok");
        defaultEnv.put("OPERMAND_STATE_DIR", "/tmp/opermand-state");
        defaultEnv.put("PATH", "/usr/bin");

        // Default scrub removes ALL sensitive variables including dynamic route tokens while keeping non-sensitive config
        java.util.Map<String, String> scrubbedAll = new java.util.LinkedHashMap<>(defaultEnv);
        ProcessCommandRunner.scrubEnvironment(scrubbedAll, java.util.Set.of());
        assertThat(scrubbedAll).containsOnlyKeys("PATH", "OPERMAND_STATE_DIR");

        // Selective preserve keeps ONLY requested client auth keys (case-insensitive) while still scrubbing other dynamic route tokens
        java.util.Map<String, String> preservedDaemon = new java.util.LinkedHashMap<>(defaultEnv);
        preservedDaemon.put("opermand_device_token", "lower-dev-tok");
        ProcessCommandRunner.scrubEnvironment(
            preservedDaemon,
            java.util.Set.of("OPERMAND_DEVICE_TOKEN", "BRIDGE_DEVICE_TOKEN", "CF_ACCESS_CLIENT_SECRET", "OPERMAND_PROD_DEVICE_TOKEN")
        );
        assertThat(preservedDaemon).containsOnlyKeys(
            "OPERMAND_DEVICE_TOKEN",
            "opermand_device_token",
            "BRIDGE_DEVICE_TOKEN",
            "CF_ACCESS_CLIENT_SECRET",
            "OPERMAND_PROD_DEVICE_TOKEN",
            "OPERMAND_STATE_DIR",
            "PATH"
        );

        // Real spawnDetached overload with preserveEnvKeys runs cleanly
        ProcessCommandRunner runner = new ProcessCommandRunner();
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        long pid = runner.spawnDetached(
            List.of(javaExe, "-version"),
            workDir,
            java.util.Set.of("OPERMAND_DEVICE_TOKEN", "BRIDGE_DEVICE_TOKEN", "CF_ACCESS_CLIENT_SECRET")
        );
        assertThat(pid).isPositive();
        ProcessHandle.of(pid).ifPresent(ph -> ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());
    }

    @Test
    @DisplayName("readBoundedUtf8 and awaitStream propagate stream I/O and execution failures instead of silently returning empty strings")
    void streamReadersPropagateIoAndExecutionFailures() {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("broken pipe");
            }
        };
        assertThatThrownBy(() -> ProcessCommandRunner.readBoundedUtf8(broken))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class);

        CompletableFuture<String> ioFailed = CompletableFuture.failedFuture(
            new UncheckedIOException(new IOException("stream io"))
        );
        assertThatThrownBy(() -> ProcessCommandRunner.awaitStream(ioFailed, "stdout"))
            .isInstanceOf(UncheckedIOException.class);

        CompletableFuture<String> otherFailed = CompletableFuture.failedFuture(new IllegalArgumentException("bad"));
        assertThatThrownBy(() -> ProcessCommandRunner.awaitStream(otherFailed, "stderr"))
            .isInstanceOf(IllegalStateException.class)
            .hasCauseInstanceOf(IllegalArgumentException.class);

        CompletableFuture<String> pending = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> ProcessCommandRunner.awaitStream(pending, "stdout"))
                .isInstanceOf(IllegalStateException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }

        CompletableFuture<String> hung = new CompletableFuture<>();
        assertThatThrownBy(() -> ProcessCommandRunner.awaitStream(hung, "stderr", 10L))
            .isInstanceOf(CommandTimeoutException.class)
            .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(hung.isCancelled()).isTrue();

        CommandTimeoutException timeoutEx = new CommandTimeoutException("timed out", new IOException("deadline"));
        assertThat(timeoutEx).isInstanceOf(IllegalStateException.class);
        assertThat(timeoutEx.getCause()).isInstanceOf(IOException.class);

        // readBoundedUtf8 caps captured payload at 1 MiB while draining the remaining stream to EOF
        int oversizeBytes = 1_048_576 + 8_192;
        byte[] payload = new byte[oversizeBytes];
        java.util.Arrays.fill(payload, (byte) 'A');
        java.io.ByteArrayInputStream bigStream = new java.io.ByteArrayInputStream(payload);
        String captured = ProcessCommandRunner.readBoundedUtf8(bigStream);
        assertThat(captured).hasSize(1_048_576);
        assertThat(bigStream.available()).isZero();

        // Single-arg TaskExecutor constructor and run(command, preserveEnvKeys) execute cleanly
        ProcessCommandRunner customExecRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r));
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        CommandRunner.CommandResult res = customExecRunner.run(
            List.of(javaExe, "-version"),
            java.util.Set.of("OPERMAND_DEVICE_TOKEN")
        );
        assertThat(res.exitCode()).isZero();
    }

    @Test
    @DisplayName("run throws CommandTimeoutException and destroys the child process when execution exceeds the timeout")
    void runThrowsCommandTimeoutExceptionOnHangingChild() {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        ProcessCommandRunner shortRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 100L);

        assertThatThrownBy(() -> shortRunner.run(List.of(javaExe, "-cp", classpath, HangingChild.class.getName())))
            .isInstanceOf(CommandTimeoutException.class)
            .hasMessageContaining("Command timed out after 100ms");
    }

    @Test
    @DisplayName("run closes child stdin immediately and forcibly destroys child process while preserving interrupt flag on interruption")
    void runClosesStdinAndCleansUpChildOnInterrupt(@TempDir Path workDir) throws Exception {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");

        // 1. Child reading stdin until EOF completes promptly because runner closes stdin right after start
        ProcessCommandRunner eofRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 5_000L);
        CommandRunner.CommandResult eofResult = eofRunner.run(List.of(javaExe, "-cp", classpath, StdinEofChild.class.getName()));
        assertThat(eofResult.exitCode()).isZero();
        assertThat(eofResult.stdout().trim()).isEqualTo("EOF");

        // 2. Interrupting caller while child is running kills child process and preserves interrupt flag
        Path pidMarker = workDir.resolve("child.pid");
        ProcessCommandRunner longRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 10_000L);
        java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                longRunner.run(List.of(javaExe, "-cp", classpath, HangingChildWithPid.class.getName(), pidMarker.toString()));
            } catch (Throwable ex) {
                thrown.set(ex);
                wasInterrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        caller.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        String pidText = "";
        while (pidText.isEmpty() && System.nanoTime() < deadline) {
            if (java.nio.file.Files.exists(pidMarker)) {
                pidText = java.nio.file.Files.readString(pidMarker).trim();
            }
            if (pidText.isEmpty()) {
                Thread.sleep(20L);
            }
        }
        assertThat(pidText).isNotEmpty();
        long childPid = Long.parseLong(pidText);
        caller.interrupt();
        caller.join(5_000L);

        assertThat(caller.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
        assertThat(wasInterrupted.get()).isTrue();
        ProcessHandle.of(childPid).ifPresent(ph ->
            ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join()
        );
        assertThat(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    public static final class HangingChild {
        public static void main(String[] args) throws InterruptedException {
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }

    public static final class HangingChildWithPid {
        public static void main(String[] args) throws Exception {
            java.nio.file.Files.writeString(Path.of(args[0]), Long.toString(ProcessHandle.current().pid()));
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }

    public static final class StdinEofChild {
        public static void main(String[] args) throws IOException {
            byte[] data = System.in.readAllBytes();
            if (data.length == 0) {
                System.out.println("EOF");
            }
        }
    }
}
