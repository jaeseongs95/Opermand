package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class ProcessCommandRunnerTest {

    @VeridgerCase("SSH_PORTAL-TC-CLI-0060")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0061")
    @Test
    @DisplayName("scrubEnvironment preserves only explicitly requested client auth keys while removing other sensitive variables")
    void scrubEnvironmentPreservesExplicitDaemonKeysAndScrubsOthers(@TempDir Path workDir) throws Exception {
        java.util.Map<String, String> defaultEnv = new java.util.LinkedHashMap<>();
        defaultEnv.put("OPERMAND_DEVICE_TOKEN", "dev-tok");
        defaultEnv.put("BRIDGE_DEVICE_TOKEN", "legacy-dev-tok");
        defaultEnv.put("CF_ACCESS_CLIENT_SECRET", "cf-secret");
        defaultEnv.put("BRIDGE_ADMIN_TOKEN", "admin-tok");
        defaultEnv.put("BRIDGE_MCP_TOKEN", "mcp-tok");
        defaultEnv.put("BRIDGE_UI_TICKET_KEY", "ui-ticket-secret");
        defaultEnv.put("BRIDGE_OIDC_CLIENT_SECRET", "oidc-client-secret");
        defaultEnv.put("BRIDGE_OAUTH_ENABLED", "true");
        defaultEnv.put("BRIDGE_DB_PASSWORD", "db-secret");
        defaultEnv.put("BRIDGE_KEYSTORE_PASSWORD", "ks-secret");
        defaultEnv.put("ANTIGRAVITY_CSRF_TOKEN", "csrf-tok");
        defaultEnv.put("NODE_OPTIONS", "--require=/tmp/x.js");
        defaultEnv.put("NODE_PATH", "/tmp/node-path");
        defaultEnv.put("JAVA_TOOL_OPTIONS", "-agentlib:jdwp");
        defaultEnv.put("JDK_JAVA_OPTIONS", "-showversion");
        defaultEnv.put("_JAVA_OPTIONS", "-Xmx32m");
        defaultEnv.put("CLASSPATH", "/tmp/evil.jar");
        defaultEnv.put("OPENSSL_CONF", "/tmp/openssl.cnf");
        defaultEnv.put("OPENSSL_ENGINES", "/tmp/engines");
        defaultEnv.put("OPENSSL_MODULES", "/tmp/modules");
        defaultEnv.put("GLIBC_TUNABLES", "glibc.malloc.check=1");
        defaultEnv.put("GCONV_PATH", "/tmp/gconv");
        defaultEnv.put("DOTNET_STARTUP_HOOKS", "/tmp/hook.dll");
        defaultEnv.put("DOTNET_ADDITIONAL_DEPS", "/tmp/deps");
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
        defaultEnv.put("LC_ALL", "C.UTF-8");
        defaultEnv.put("XDG_RUNTIME_DIR", "/run/user/1000");
        defaultEnv.put("AWS_SECRET_ACCESS_KEY", "aws-secret");
        defaultEnv.put("GITHUB_TOKEN", "ghp_secret");
        defaultEnv.put("GH_TOKEN", "gho_secret");
        defaultEnv.put("OPENAI_API_KEY", "sk-openai-secret");
        defaultEnv.put("ANTHROPIC_API_KEY", "sk-ant-secret");
        defaultEnv.put("NPM_TOKEN", "npm_secret");
        defaultEnv.put("CLOUDFLARE_API_TOKEN", "cf-api-secret");
        defaultEnv.put("DATABASE_URL", "postgres://user:pass@host/db");
        defaultEnv.put("MY_PROD_TOKEN", "my-prod-secret");
        defaultEnv.put("PYTHONPATH", "/tmp/py");
        defaultEnv.put("PERL5OPT", "-Mevil");
        defaultEnv.put("RUBYOPT", "-revil");
        defaultEnv.put("BASH_ENV", "/tmp/evil.sh");
        defaultEnv.put("ENV", "/tmp/evil-sh");
        defaultEnv.put("IFS", "/");
        defaultEnv.put("PROMPT_COMMAND", "evil");
        defaultEnv.put("SHELLOPTS", "xtrace");
        defaultEnv.put("BASHOPTS", "extdebug");
        defaultEnv.put("PS4", "$(evil)");

        // Default allowlist scrub removes ALL non-allowlisted secrets and injection vars while keeping OS/runtime base keys
        java.util.Map<String, String> scrubbedAll = new java.util.LinkedHashMap<>(defaultEnv);
        ProcessCommandRunner.scrubEnvironment(scrubbedAll, java.util.Set.of());
        assertThat(scrubbedAll).containsOnlyKeys("PATH", "OPERMAND_STATE_DIR", "LC_ALL", "XDG_RUNTIME_DIR");

        // Selective preserve keeps ONLY non-forbidden exact requested keys (case-insensitive, no whitespace padding) and NEVER allows forbidden injection or admin keys
        java.util.Map<String, String> preservedDaemon = new java.util.LinkedHashMap<>(defaultEnv);
        preservedDaemon.put("opermand_device_token", "lower-dev-tok");
        java.util.Set<String> requestedPreserve = new java.util.HashSet<>();
        requestedPreserve.add(null);
        requestedPreserve.add("   ");
        requestedPreserve.add("OPERMAND_DEVICE_TOKEN");
        requestedPreserve.add("BRIDGE_DEVICE_TOKEN");
        requestedPreserve.add("CF_ACCESS_CLIENT_SECRET");
        requestedPreserve.add("OPERMAND_PROD_DEVICE_TOKEN");
        requestedPreserve.add(" OPERMAND_TEST_DEVICE_TOKEN ");
        requestedPreserve.add("LD_PRELOAD");
        requestedPreserve.add("DYLD_INSERT_LIBRARIES");
        requestedPreserve.add("JAVA_TOOL_OPTIONS");
        requestedPreserve.add("_JAVA_OPTIONS");
        requestedPreserve.add("JDK_JAVA_OPTIONS");
        requestedPreserve.add("NODE_OPTIONS");
        requestedPreserve.add("PYTHONPATH");
        requestedPreserve.add("PERL5OPT");
        requestedPreserve.add("RUBYOPT");
        requestedPreserve.add("BASH_ENV");
        requestedPreserve.add("ENV");
        requestedPreserve.add("IFS");
        requestedPreserve.add("PROMPT_COMMAND");
        requestedPreserve.add("COMSPEC");
        requestedPreserve.add("PATHEXT");
        requestedPreserve.add("BRIDGE_ADMIN_TOKEN");
        requestedPreserve.add("BRIDGE_UI_TICKET_KEY");
        requestedPreserve.add("BRIDGE_OIDC_CLIENT_SECRET");
        requestedPreserve.add("BRIDGE_OAUTH_ENABLED");
        requestedPreserve.add("BRIDGE_DB_PASSWORD");
        requestedPreserve.add("BRIDGE_KEYSTORE_PASSWORD");
        requestedPreserve.add("ANTIGRAVITY_CSRF_TOKEN");
        requestedPreserve.add("CLASSPATH");
        requestedPreserve.add("OPENSSL_CONF");
        requestedPreserve.add("OPENSSL_ENGINES");
        requestedPreserve.add("OPENSSL_MODULES");
        requestedPreserve.add("GLIBC_TUNABLES");
        requestedPreserve.add("GCONV_PATH");
        requestedPreserve.add("SHELLOPTS");
        requestedPreserve.add("BASHOPTS");
        requestedPreserve.add("PS4");
        requestedPreserve.add("NODE_PATH");
        requestedPreserve.add("DOTNET_STARTUP_HOOKS");
        requestedPreserve.add("DOTNET_ADDITIONAL_DEPS");
        ProcessCommandRunner.scrubEnvironment(preservedDaemon, requestedPreserve);
        assertThat(preservedDaemon).containsOnlyKeys(
            "OPERMAND_DEVICE_TOKEN",
            "opermand_device_token",
            "BRIDGE_DEVICE_TOKEN",
            "CF_ACCESS_CLIENT_SECRET",
            "OPERMAND_PROD_DEVICE_TOKEN",
            "OPERMAND_STATE_DIR",
            "PATH",
            "LC_ALL",
            "XDG_RUNTIME_DIR"
        );

        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey(null)).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("   ")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("LD_PRELOAD")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("dyld_library_path")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("PYTHONSTARTUP")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("PERL5LIB")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("RUBYLIB")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("JAVA_TOOL_OPTIONS")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("BRIDGE_ADMIN_TOKEN")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("BRIDGE_UI_TICKET_KEY")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("BRIDGE_OIDC_CLIENT_SECRET")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("ANTIGRAVITY_CSRF_TOKEN")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("CLASSPATH")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("OPENSSL_CONF")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("SHELLOPTS")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("GLIBC_TUNABLES")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("GCONV_PATH")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("PS4")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("NODE_PATH")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("DOTNET_STARTUP_HOOKS")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("MY_CUSTOM_AUTH_TOKEN")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey(" OPERMAND_PROD_DEVICE_TOKEN ")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("OPERMAND_CUSTOM_ROUTE_TOKEN")).isTrue();
        assertThat(ProcessCommandRunner.isForbiddenPreservedEnvKey("OPERMAND_PROD_ROUTE_TOKEN")).isFalse();

        // Real spawnDetached overload with preserveEnvKeys verifies preserved key passes and forbidden key is scrubbed
        Path envDumpFile = workDir.resolve("detached-env.txt");
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String cp = System.getProperty("java.class.path");
        Process parentProc = spawnDetachedProbeParent(javaExe, cp, envDumpFile);
        String parentOut;
        try (InputStream pIn = parentProc.getInputStream()) {
            assertThat(parentProc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            parentOut = new String(pIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertThat(parentProc.exitValue()).as("DetachedEnvProbeParent output: %s", parentOut).isZero();
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while ((!Files.isRegularFile(envDumpFile) || Files.size(envDumpFile) == 0L) && System.nanoTime() < deadlineNanos) {
            Thread.onSpinWait();
        }
        assertThat(Files.isRegularFile(envDumpFile)).isTrue();
        String dumped = Files.readString(envDumpFile, java.nio.charset.StandardCharsets.UTF_8).strip();
        assertThat(dumped).contains("KEEP=kept-route-val")
            .contains("FORBIDDEN=null")
            .contains("SECRET=null");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0123")
    @Test
    @DisplayName("runStartedProcess invokes terminator exactly once when waitFor times out and process stays alive")
    void runStartedProcessTerminatesOnceOnTimeout() {
        java.util.concurrent.atomic.AtomicInteger terminateCalls = new java.util.concurrent.atomic.AtomicInteger();
        Process stubborn = new Process() {
            @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
            @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
            @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
            @Override public int waitFor() { return -1; }
            @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) { return false; }
            @Override public int exitValue() { throw new IllegalThreadStateException("still alive"); }
            @Override public void destroy() { }
            @Override public boolean isAlive() { return true; }
        };
        try (org.springframework.core.task.SimpleAsyncTaskExecutor exec =
                 new org.springframework.core.task.SimpleAsyncTaskExecutor("proc-once-")) {
            exec.setVirtualThreads(true);
            ProcessCommandRunner runner = new ProcessCommandRunner(exec, 50L, _ -> {}, _ -> terminateCalls.incrementAndGet());
            assertThatThrownBy(() -> runner.runStartedProcess(() -> stubborn, "stubborn-cmd"))
                .isInstanceOf(CommandTimeoutException.class);
            assertThat(terminateCalls.get()).isEqualTo(1);
        }
    }

    private static Process spawnDetachedProbeParent(String javaExe, String cp, Path dumpFile) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(javaExe, "-cp", cp, DetachedEnvProbeParent.class.getName(), javaExe, cp, dumpFile.toString());
        java.util.Map<String, String> env = pb.environment();
        env.put("OPERMAND_PROD_ROUTE_TOKEN", "kept-route-val");
        env.put("JAVA_TOOL_OPTIONS", "-Dprobe.java.tool=1");
        env.put("BRIDGE_ADMIN_TOKEN", "must-drop-admin");
        pb.redirectErrorStream(true);
        return pb.start();
    }

    public static final class DetachedEnvProbeParent {
        static void main(String[] args) throws Exception {
            ProcessCommandRunner runner = new ProcessCommandRunner();
            Path dumpFile = Path.of(args[2]);
            long pid = runner.spawnDetached(
                List.of(args[0], "-cp", args[1], DetachedEnvDumpChild.class.getName(), dumpFile.toString()),
                dumpFile.getParent(),
                java.util.Set.of("OPERMAND_PROD_ROUTE_TOKEN", "JAVA_TOOL_OPTIONS", "BRIDGE_ADMIN_TOKEN")
            );
            ProcessHandle.of(pid).ifPresent(ph -> ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());
        }
    }

    public static final class DetachedEnvDumpChild {
        static void main(String[] args) throws IOException {
            String out = "KEEP=" + System.getenv("OPERMAND_PROD_ROUTE_TOKEN")
                + ",FORBIDDEN=" + System.getenv("JAVA_TOOL_OPTIONS")
                + ",SECRET=" + System.getenv("BRIDGE_ADMIN_TOKEN");
            Files.writeString(Path.of(args[0]), out, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0062")
    @Test
    @DisplayName("readBoundedUtf8 and awaitStream propagate stream I/O and execution failures instead of silently returning empty strings")
    void streamReadersPropagateIoAndExecutionFailures() {
        try (InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("broken pipe");
            }
        }) {
            assertThatThrownBy(() -> ProcessCommandRunner.readBoundedUtf8(broken))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(IOException.class);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }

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
            boolean _ = Thread.interrupted();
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0063")
    @Test
    @DisplayName("run throws CommandTimeoutException and destroys the child process when execution exceeds the timeout")
    void runThrowsCommandTimeoutExceptionOnHangingChild() {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        ProcessCommandRunner shortRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 100L);

        assertThatThrownBy(() -> shortRunner.run(List.of(javaExe, "-cp", classpath, HangingChild.class.getName())))
            .isInstanceOf(CommandTimeoutException.class)
            .hasMessageContaining("Command timed out after 100ms");

        assertThatThrownBy(() -> new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 0L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");
        assertThatThrownBy(() -> new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), -1L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0064")
    @Test
    @DisplayName("run interruption cleans up descendant process tree and restores interrupt flag")
    void runInterruptDestroysDescendantProcessTreeAndRestoresInterrupt(@TempDir Path workDir) throws Exception {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        Path grandchildPidFile = workDir.resolve("interrupt-grandchild.pid");
        ProcessCommandRunner longRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 10_000L);
        java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                longRunner.run(List.of(
                    javaExe, "-cp", classpath, SpawningGrandchildParent.class.getName(), javaExe, classpath, grandchildPidFile.toString()
                ));
            } catch (Throwable ex) {
                thrown.set(ex);
                wasInterrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        String pidText = startAndAwaitNonEmptyFile(caller, workDir, grandchildPidFile, TimeUnit.SECONDS.toNanos(5));
        assertThat(pidText).isNotEmpty();
        long grandchildPid = Long.parseLong(pidText);
        caller.interrupt();
        caller.join(5_000L);

        assertThat(caller.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
        assertThat(wasInterrupted.get()).isTrue();
        ProcessHandle.of(grandchildPid).ifPresent(ph ->
            ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join()
        );
        assertThat(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0065")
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
        String pidText = startAndAwaitNonEmptyFile(caller, workDir, pidMarker, TimeUnit.SECONDS.toNanos(5));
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0066")
    @Test
    @DisplayName("run timeout forcibly destroys descendant process tree so grandchildren holding pipes never block cleanup")
    void runTimeoutDestroysDescendantProcessTreePromptly(@TempDir Path workDir) throws Exception {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        Path grandchildPidFile = workDir.resolve("grandchild.pid");
        ProcessCommandRunner shortRunner = new ProcessCommandRunner(r -> Thread.ofVirtual().start(r), 2_500L);

        long startNanos = System.nanoTime();
        assertThatThrownBy(() -> shortRunner.run(List.of(
            javaExe, "-cp", classpath, SpawningGrandchildParent.class.getName(), javaExe, classpath, grandchildPidFile.toString()
        )))
            .isInstanceOf(CommandTimeoutException.class)
            .hasMessageContaining("Command timed out after 2500ms");
        long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(elapsedMs).isLessThan(10_000L);

        assertThat(java.nio.file.Files.exists(grandchildPidFile)).isTrue();
        long grandchildPid = Long.parseLong(java.nio.file.Files.readString(grandchildPidFile).trim());
        ProcessHandle.of(grandchildPid).ifPresent(ph ->
            ph.onExit().orTimeout(3, java.util.concurrent.TimeUnit.SECONDS).join()
        );
        assertThat(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0067")
    @Test
    @DisplayName("runForAntigravityWake delivers exact 4 Antigravity vars to real child process while run(preserveEnvKeys) strips them and all forbidden secrets")
    void realChildProcessSeparatesAntigravityWakeFromUntrustedPreserve() throws Exception {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        Process started = startWakeScrubProbe(javaExe, classpath);
        String output;
        try (InputStream in = started.getInputStream()) {
            output = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertThat(started.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(started.exitValue()).as("probe output: %s", output).isZero();
        String[] lines = output.trim().split("\\R");
        assertThat(lines).hasSize(2);
        assertThat(lines[0]).isEqualTo(
            "WAKE:LS=127.0.0.1:41234,CSRF=csrf-probe-val,PROJ=proj-probe-val,EXE=/bin/agentapi,"
                + "EXTRA=null,MALLOC=null,GRADLE=null,SECRET_FILE=null,VAULT=null,OIDC_SUB=null,"
                + "CODEX=null,AWS=null,GH=null,OPENAI=null"
        );
        assertThat(lines[1]).isEqualTo(
            "UNTRUSTED:LS=null,CSRF=null,PROJ=null,EXE=null,"
                + "EXTRA=null,MALLOC=null,GRADLE=null,SECRET_FILE=null,VAULT=null,OIDC_SUB=null,"
                + "CODEX=null,AWS=null,GH=null,OPENAI=null"
        );
    }

    private static String startAndAwaitNonEmptyFile(Thread caller, Path watchDir, Path targetFile, long timeoutNanos)
        throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeoutNanos;
        try (WatchService watcher = FileSystems.getDefault().newWatchService()) {
            watchDir.register(watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
            caller.start();
            while (true) {
                if (Files.isRegularFile(targetFile)) {
                    String content = Files.readString(targetFile).trim();
                    if (!content.isEmpty()) {
                        return content;
                    }
                }
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return "";
                }
                WatchKey key = watcher.poll(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(100L)), TimeUnit.NANOSECONDS);
                if (key != null) {
                    key.pollEvents();
                    key.reset();
                }
            }
        }
    }

    private static Process startWakeScrubProbe(String javaExe, String classpath) throws IOException {
        ProcessBuilder parent = new ProcessBuilder(
            javaExe, "-cp", classpath, WakeScrubProbeParent.class.getName(), javaExe, classpath
        );
        java.util.Map<String, String> env = parent.environment();
        env.put("ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234");
        env.put("ANTIGRAVITY_CSRF_TOKEN", "csrf-probe-val");
        env.put("ANTIGRAVITY_PROJECT_ID", "proj-probe-val");
        env.put("ANTIGRAVITY_AGENTAPI_EXE", "/bin/agentapi");
        env.put("ANTIGRAVITY_EXTRA_SECRET", "must-drop-extra");
        env.put("MALLOC_CONF", "prof:true");
        env.put("GRADLE_OPTS", "-showversion");
        env.put("OPERMAND_SECRET_ENV_FILE", "/tmp/secret.env");
        env.put("BRIDGE_VAULT_TOKEN_REF", "vault-ref");
        env.put("BRIDGE_OIDC_OWNER_SUBJECT", "sub-123");
        env.put("CODEX_MANAGED_PACKAGE_ROOT", "/tmp/codex");
        env.put("AWS_SECRET_ACCESS_KEY", "aws-secret");
        env.put("GITHUB_TOKEN", "ghp-secret");
        env.put("OPENAI_API_KEY", "openai-secret");
        parent.redirectErrorStream(true);
        return parent.start();
    }

    public static final class WakeScrubProbeParent {
        static void main(String[] args) {
            ProcessCommandRunner runner = new ProcessCommandRunner();
            List<String> childCmd = List.of(args[0], "-cp", args[1], EnvDumpChild.class.getName());
            CommandRunner.CommandResult wake = runner.runForAntigravityWake(childCmd);
            CommandRunner.CommandResult untrusted = runner.run(childCmd, java.util.Set.of(
                "ANTIGRAVITY_LS_ADDRESS",
                "ANTIGRAVITY_CSRF_TOKEN",
                "ANTIGRAVITY_PROJECT_ID",
                "ANTIGRAVITY_AGENTAPI_EXE",
                "ANTIGRAVITY_EXTRA_SECRET",
                "MALLOC_CONF",
                "GRADLE_OPTS",
                "OPERMAND_SECRET_ENV_FILE",
                "BRIDGE_VAULT_TOKEN_REF",
                "BRIDGE_OIDC_OWNER_SUBJECT",
                "CODEX_MANAGED_PACKAGE_ROOT",
                "AWS_SECRET_ACCESS_KEY",
                "GITHUB_TOKEN",
                "OPENAI_API_KEY"
            ));
            if (wake.exitCode() != 0 || untrusted.exitCode() != 0) {
                System.err.println("child failed wake=" + wake.exitCode() + " untrusted=" + untrusted.exitCode());
                System.exit(2);
            }
            System.out.println("WAKE:" + wake.stdout().trim());
            System.out.println("UNTRUSTED:" + untrusted.stdout().trim());
        }
    }

    public static final class EnvDumpChild {
        static void main(String[] args) {
            System.out.println(
                "LS=" + System.getenv("ANTIGRAVITY_LS_ADDRESS")
                    + ",CSRF=" + System.getenv("ANTIGRAVITY_CSRF_TOKEN")
                    + ",PROJ=" + System.getenv("ANTIGRAVITY_PROJECT_ID")
                    + ",EXE=" + System.getenv("ANTIGRAVITY_AGENTAPI_EXE")
                    + ",EXTRA=" + System.getenv("ANTIGRAVITY_EXTRA_SECRET")
                    + ",MALLOC=" + System.getenv("MALLOC_CONF")
                    + ",GRADLE=" + System.getenv("GRADLE_OPTS")
                    + ",SECRET_FILE=" + System.getenv("OPERMAND_SECRET_ENV_FILE")
                    + ",VAULT=" + System.getenv("BRIDGE_VAULT_TOKEN_REF")
                    + ",OIDC_SUB=" + System.getenv("BRIDGE_OIDC_OWNER_SUBJECT")
                    + ",CODEX=" + System.getenv("CODEX_MANAGED_PACKAGE_ROOT")
                    + ",AWS=" + System.getenv("AWS_SECRET_ACCESS_KEY")
                    + ",GH=" + System.getenv("GITHUB_TOKEN")
                    + ",OPENAI=" + System.getenv("OPENAI_API_KEY")
            );
        }
    }

    public static final class SpawningGrandchildParent {
        static void main(String[] args) throws Exception {
            ProcessBuilder grandchild = new ProcessBuilder(args[0], "-cp", args[1], HangingChildWithPid.class.getName(), args[2]);
            grandchild.inheritIO();
            Process started = grandchild.start();
            started.waitFor();
        }
    }

    public static final class HangingChild {
        static void main(String[] args) throws InterruptedException {
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }

    public static final class HangingChildWithPid {
        static void main(String[] args) throws Exception {
            java.nio.file.Files.writeString(Path.of(args[0]), Long.toString(ProcessHandle.current().pid()));
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }

    public static final class StdinEofChild {
        static void main(String[] args) throws IOException {
            byte[] data = System.in.readAllBytes();
            if (data.length == 0) {
                System.out.println("EOF");
            }
        }
    }
}
