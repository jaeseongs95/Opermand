package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.autostart.CommandTimeoutException;
import io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class CompletionWakerTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String SESSION_UUID = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    private static final String RECEIPT_UUID = "11111111-2222-4333-8444-555555555555";

    private static StandardEnvironment envOf(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0098")
    @Test
    @DisplayName("Validates UUID targets, defers Claude Code to native asyncRewake, and rejects unsupported hosts")
    void validatesTargetsAndDefersClaudeCode() {
        CommandRunner neverCalled = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { throw new AssertionError("Should not run"); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { throw new AssertionError(); }
        };
        CompletionWaker waker = new CompletionWaker(envOf(Map.of()), JSON, neverCalled);

        assertThat(waker.wake("antigravity", "not-a-uuid", RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThat(waker.wake("codex", SESSION_UUID, "bad-receipt", null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThat(waker.wake("claude-code", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.deferred("CLAUDE_NATIVE_HOOK_WAITING"));
        assertThat(waker.wake("generic", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("HOST_WAKE_UNSUPPORTED"));
        assertThat(waker.wake(HostKind.CLAUDE_CODE, SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.deferred("CLAUDE_NATIVE_HOOK_WAITING"));
        assertThat(waker.wake(HostKind.CODEX, "not-a-uuid", RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThat(waker.wake(HostKind.ANTIGRAVITY, SESSION_UUID, null, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThatThrownBy(() -> waker.wake((HostKind) null, SESSION_UUID, RECEIPT_UUID, null))
            .isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0099")
    @Test
    @DisplayName("Rejects extended Windows device prefix entries in PATH before Path.of normalization")
    void rejectsExtendedDevicePrefixInPath(@TempDir Path tempDir) throws Exception {
        Path fakeCodex = Files.writeString(tempDir.resolve("codex.exe"), "bin", StandardCharsets.UTF_8);
        Path fakeCodexUnix = Files.writeString(tempDir.resolve("codex"), "bin", StandardCharsets.UTF_8);
        String extendedDir = "\\\\?\\" + tempDir.toAbsolutePath();
        CommandRunner failIfCalled = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { throw new AssertionError("Should not run: " + command); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { throw new AssertionError(); }
        };
        CompletionWaker waker = new CompletionWaker(
            envOf(Map.of("PATH", extendedDir, "path.separator", ";")),
            JSON,
            failIfCalled
        );
        assertThat(Files.isRegularFile(fakeCodex)).isTrue();
        assertThat(Files.isRegularFile(fakeCodexUnix)).isTrue();
        assertThat(waker.wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));

        // Reject extended prefixes, NUL, newlines, and outer whitespace across all path env vars
        for (String badPath : List.of(
            "\\\\?\\" + tempDir.toAbsolutePath().resolve("codex.exe"),
            "\0" + fakeCodex,
            fakeCodex + "\n",
            " " + fakeCodex,
            "\\\\?\\" + tempDir.toAbsolutePath()
        )) {
            CompletionWaker badCodexWaker = new CompletionWaker(
                envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", badPath, "CODEX_MANAGED_PACKAGE_ROOT", badPath)),
                JSON,
                failIfCalled
            );
            assertThat(badCodexWaker.wake("codex", SESSION_UUID, RECEIPT_UUID, null))
                .as("bad codex path: %s", badPath)
                .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
            CompletionWaker badAgyWaker = new CompletionWaker(
                envOf(Map.of("ANTIGRAVITY_AGENTAPI_EXE", badPath, "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:1234", "ANTIGRAVITY_CSRF_TOKEN", "tok")),
                JSON,
                failIfCalled
            );
            assertThat(badAgyWaker.wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
                .as("bad agy path: %s", badPath)
                .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0100")
    @Test
    @DisplayName("Wakes idle Antigravity conversation directly via agentapi send-message with explicit env allowlist")
    void wakesAntigravityDirectlyWithAllowlistedEnv(@TempDir Path tempDir) throws Exception {
        Path fakeAgentApi = tempDir.resolve("antigravity-agentapi.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);

        List<List<String>> calls = new ArrayList<>();
        List<List<String>> wakeCalls = new ArrayList<>();
        CommandRunner okRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                calls.add(command);
                return new CommandResult(0, "{}", "");
            }
            @Override
            public CommandResult runForAntigravityWake(List<String> command) {
                wakeCalls.add(command);
                return new CommandResult(0, "{}", "");
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };

        StandardEnvironment env = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-abc",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-token-value"
        ));

        CompletionWaker waker = new CompletionWaker(env, JSON, okRunner);
        CompletionWaker.WakeResult result = waker.wake("antigravity", SESSION_UUID, RECEIPT_UUID, null);
        assertThat(result).isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(calls).isEmpty();
        assertThat(wakeCalls).hasSize(1);
        assertThat(wakeCalls.getFirst()).containsExactly(
            fakeAgentApi.toString(), "agentapi", "send-message", SESSION_UUID, "[opermand:completion:" + RECEIPT_UUID + "]"
        );

        // Missing executable or forbidden script extensions (.ps1/.cmd/.vbs/.js) fail closed
        assertThat(new CompletionWaker(envOf(Map.of()), JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE"));
        for (String ext : List.of("bad.ps1", "bad.cmd", "bad.vbs", "bad.js")) {
            Path scriptFile = tempDir.resolve(ext);
            Files.writeString(scriptFile, "echo hi", StandardCharsets.UTF_8);
            assertThat(new CompletionWaker(env, JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, scriptFile.toString()))
                .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE"));
        }
        StandardEnvironment noLs = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-abc",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString()
        ));
        assertThat(new CompletionWaker(noLs, JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_LS_CONNECTION_MISSING"));
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0101")
    @Test
    @DisplayName("Wakes idle Codex thread via explicit executable, managed root, or PATH and classifies failures")
    void wakesCodexAcrossLaunchersAndClassifiesFailures(@TempDir Path tempDir) throws Exception {
        Path binDir = tempDir.resolve("bin");
        Files.createDirectories(binDir);
        Path codexBin = binDir.resolve("codex");
        Files.writeString(codexBin, "bin", StandardCharsets.UTF_8);

        List<List<String>> calls = new ArrayList<>();
        CommandRunner okRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                calls.add(command);
                return new CommandResult(0, "", "");
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };

        // 1. PATH discovery
        StandardEnvironment pathEnv = envOf(Map.of("PATH", binDir + ";" + tempDir));
        CompletionWaker.WakeResult res = new CompletionWaker(pathEnv, JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null);
        assertThat(res).isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(calls.getFirst()).containsExactly(
            codexBin.toString(), "queue", "--thread", SESSION_UUID, "--message", "[opermand:completion:" + RECEIPT_UUID + "]", "--resume"
        );

        // 2. CODEX_MANAGED_PACKAGE_ROOT + node
        Path managedRoot = tempDir.resolve("managed");
        Files.createDirectories(managedRoot.resolve("bin"));
        Path codexJs = managedRoot.resolve("bin").resolve("codex.js");
        Files.writeString(codexJs, "console.log('ok')", StandardCharsets.UTF_8);
        Path nodeBin = binDir.resolve("node");
        Files.writeString(nodeBin, "bin", StandardCharsets.UTF_8);
        calls.clear();
        StandardEnvironment managedEnv = envOf(Map.of(
            "CODEX_MANAGED_PACKAGE_ROOT", managedRoot.toString(),
            "PATH", binDir.toString()
        ));
        assertThat(new CompletionWaker(managedEnv, JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(calls.getFirst()).containsExactly(
            nodeBin.toString(), codexJs.toString(), "queue", "--thread", SESSION_UUID, "--message", "[opermand:completion:" + RECEIPT_UUID + "]", "--resume"
        );

        // 3. No active session / missing rollout -> unavailable
        CommandRunner noSessionRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(1, "", "Error: No active session found"); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
        assertThat(new CompletionWaker(pathEnv, JSON, noSessionRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_NO_ACTIVE_SESSION"));
        CommandRunner noRolloutRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(1, "", "Error: no rollout found for thread id " + SESSION_UUID); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
        assertThat(new CompletionWaker(pathEnv, JSON, noRolloutRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_NO_ACTIVE_SESSION"));

        // 4. Timeout -> unknown
        CommandRunner timeoutRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { throw new CommandTimeoutException("Command timed out after 15s"); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
        assertThat(new CompletionWaker(pathEnv, JSON, timeoutRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_TIMEOUT"));

        // 5. Missing executable
        assertThat(new CompletionWaker(envOf(Map.of()), JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0102")
    @Test
    @DisplayName("Classifies Antigravity send errors and Codex explicit/PATH/exit boundaries")
    void classifiesAntigravityAndCodexErrorBoundaries(@TempDir Path tempDir) throws Exception {
        Path fakeExe = tempDir.resolve("agentapi.exe");
        Files.writeString(fakeExe, "bin", StandardCharsets.UTF_8);
        StandardEnvironment agEnv = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-1",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeExe.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-val"
        ));

        // Antigravity send-message non-zero, timeout, exec failure
        assertThat(new CompletionWaker(agEnv, JSON, fixedRun(new CommandRunner.CommandResult(2, "", "fail")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_EXIT_NONZERO"));
        assertThat(new CompletionWaker(agEnv, JSON, throwingRun(new CommandTimeoutException("Command timed out")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_TIMEOUT"));
        assertThat(new CompletionWaker(agEnv, JSON, throwingRun(new IllegalStateException("io fail")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_EXEC_FAILED"));

        // Codex explicit OPERMAND_WAKE_EXECUTABLE, forbidden .bat/.cmd, generic non-zero, generic runtime error, Path fallback
        Path codexExe = tempDir.resolve("codex.exe");
        Files.writeString(codexExe, "bin", StandardCharsets.UTF_8);
        Path badCmd = tempDir.resolve("codex.cmd");
        Files.writeString(badCmd, "@echo off", StandardCharsets.UTF_8);

        assertThat(new CompletionWaker(envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", codexExe.toString())), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(new CompletionWaker(envOf(Map.of()), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, badCmd.toString()))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        assertThat(new CompletionWaker(envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", codexExe.toString())), JSON,
            fixedRun(new CommandRunner.CommandResult(3, "", "unexpected daemon error"))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_EXIT_NONZERO"));
        assertThat(new CompletionWaker(envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", codexExe.toString())), JSON,
            throwingRun(new IllegalStateException("exec failed"))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_EXEC_FAILED"));

        // Mixed-case Path property + single-entry Windows-style path + colon separator path
        assertThat(new CompletionWaker(envOf(Map.of("Path", tempDir.toString())), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(new CompletionWaker(envOf(Map.of("PATH", tempDir.toString(), "path.separator", ";")), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        // Invalid managed root containing traversal segment falls closed
        assertThat(new CompletionWaker(envOf(Map.of("CODEX_MANAGED_PACKAGE_ROOT", tempDir + "/../escape")), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));

        // Additional cross-platform boundaries: null/blank inputs, partial Antigravity LS env, directory-as-exe, colon PATH, managed root without node/codex.js, null error message/stderr
        CompletionWaker emptyWaker = new CompletionWaker(envOf(Map.of()), JSON, fixedRun(new CommandRunner.CommandResult(0, "", "")));
        assertThat(emptyWaker.wake((String) null, SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("HOST_WAKE_UNSUPPORTED"));
        assertThatThrownBy(() -> emptyWaker.wake((HostKind) null, SESSION_UUID, RECEIPT_UUID, null))
            .isInstanceOf(NullPointerException.class);
        assertThat(emptyWaker.wake("codex", null, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThat(emptyWaker.wake("codex", SESSION_UUID, null, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("INVALID_WAKE_TARGET"));
        assertThat(emptyWaker.wake("antigravity", SESSION_UUID, RECEIPT_UUID, tempDir.toString()))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE"));
        assertThat(emptyWaker.wake("codex", SESSION_UUID, RECEIPT_UUID, tempDir.resolve("missing.exe").toString()))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        assertThat(new CompletionWaker(envOf(Map.of(
            "ANTIGRAVITY_AGENTAPI_EXE", fakeExe.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234"
        )), JSON, fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_LS_CONNECTION_MISSING"));
        assertThat(new CompletionWaker(envOf(Map.of(
            "ANTIGRAVITY_AGENTAPI_EXE", fakeExe.toString(),
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-only"
        )), JSON, fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_LS_CONNECTION_MISSING"));

        // Managed root exists with codex.js but no node in PATH -> falls back to PATH lookup and fails closed when absent
        Path managedNoNode = tempDir.resolve("managed-no-node");
        Files.createDirectories(managedNoNode.resolve("bin"));
        Files.writeString(managedNoNode.resolve("bin").resolve("codex.js"), "ok", StandardCharsets.UTF_8);
        assertThat(new CompletionWaker(envOf(Map.of("CODEX_MANAGED_PACKAGE_ROOT", managedNoNode.toString())), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        // Managed root without bin/codex.js -> falls back cleanly
        Path managedEmpty = tempDir.resolve("managed-empty");
        Files.createDirectories(managedEmpty);
        assertThat(new CompletionWaker(envOf(Map.of("CODEX_MANAGED_PACKAGE_ROOT", managedEmpty.toString(), "PATH", "  ")), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));

        // Managed root whose bin directory is a symlink/junction must be rejected fail-closed.
        Path realBinDir = tempDir.resolve("real-managed-bin");
        Files.createDirectories(realBinDir);
        Files.writeString(realBinDir.resolve("codex.js"), "ok", StandardCharsets.UTF_8);
        Path linkedManagedRoot = tempDir.resolve("managed-linked");
        Files.createDirectories(linkedManagedRoot);
        Path binLink = linkedManagedRoot.resolve("bin");
        io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(binLink, realBinDir);
        try {
            assertThat(new CompletionWaker(envOf(Map.of(
                "CODEX_MANAGED_PACKAGE_ROOT", linkedManagedRoot.toString(),
                "PATH", tempDir.toString()
            )), JSON, fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
                .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        } finally {
            Files.deleteIfExists(binLink);
        }

        // Colon-separated PATH with empty, whitespace-only, and nonexistent segments and null-message runtime failure / null stderr
        Path posixBin = tempDir.resolve("posix-bin");
        Files.createDirectories(posixBin);
        Files.writeString(posixBin.resolve("codex"), "bin", StandardCharsets.UTF_8);
        assertThat(new CompletionWaker(envOf(Map.of(
            "PATH", ": :/no/such/opermand/dir:" + posixBin,
            "path.separator", ":"
        )), JSON, fixedRun(new CommandRunner.CommandResult(1, "", null))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_EXIT_NONZERO"));
        // Leading/trailing whitespace around a PATH segment must NOT be trimmed silently.
        assertThat(new CompletionWaker(envOf(Map.of(
            "PATH", " " + posixBin,
            "path.separator", ";"
        )), JSON, fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        assertThat(new CompletionWaker(envOf(Map.of(
            "PATH", posixBin + " ",
            "path.separator", ";"
        )), JSON, fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
        assertThat(new CompletionWaker(envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", codexExe.toString())), JSON,
            throwingRun(new IllegalStateException((String) null))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_EXEC_FAILED"));
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0103")
    @Test
    @DisplayName("Classifies timeout failures by exception type and cause chain rather than message substring matching")
    void classifiesTimeoutsByExceptionTypeNotMessageText(@TempDir Path tempDir) throws Exception {
        Path codexExe = tempDir.resolve("codex.exe");
        Files.writeString(codexExe, "bin", StandardCharsets.UTF_8);
        StandardEnvironment codexEnv = envOf(Map.of("OPERMAND_WAKE_EXECUTABLE", codexExe.toString()));

        Path agExe = tempDir.resolve("agentapi.exe");
        Files.writeString(agExe, "bin", StandardCharsets.UTF_8);
        StandardEnvironment agEnv = envOf(Map.of(
            "ANTIGRAVITY_AGENTAPI_EXE", agExe.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-val"
        ));

        for (RuntimeException timeoutFailure : List.of(
            new CommandTimeoutException("child exceeded limit"),
            new UncheckedIOException(new HttpTimeoutException("http request deadline")),
            new UncheckedIOException(new SocketTimeoutException("socket read deadline")),
            new IllegalStateException("wrapped", new TimeoutException("future deadline"))
        )) {
            assertThat(new CompletionWaker(codexEnv, JSON, throwingRun(timeoutFailure))
                .wake("codex", SESSION_UUID, RECEIPT_UUID, null))
                .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_TIMEOUT"));
            assertThat(new CompletionWaker(agEnv, JSON, throwingRun(timeoutFailure))
                .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
                .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_TIMEOUT"));
        }

        // Unrelated IllegalStateException whose message happens to contain "timed out" must NOT be misclassified.
        RuntimeException misleadingMessage = new IllegalStateException("path timed out dir");
        assertThat(new CompletionWaker(codexEnv, JSON, throwingRun(misleadingMessage))
            .wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_EXEC_FAILED"));
        assertThat(new CompletionWaker(agEnv, JSON, throwingRun(misleadingMessage))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_EXEC_FAILED"));
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0104")
    @Test
    @DisplayName("CompletionWaker integrates with real ProcessCommandRunner so child receives exact 4 Antigravity wake env vars and no untrusted secrets")
    void wakesAntigravityThroughRealProcessCommandRunnerWithExactAllowlist(@TempDir Path tempDir) throws Exception {
        String javaExe = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("java.class.path");
        Path fakeAgentApi = tempDir.resolve("antigravity-agentapi.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);
        Path dumpFile = tempDir.resolve("wake-env.txt");

        ProcessBuilder parent = new ProcessBuilder(
            javaExe, "-cp", classpath,
            WakeIntegrationProbeParent.class.getName(),
            javaExe, classpath, fakeAgentApi.toString(), dumpFile.toString()
        );
        Map<String, String> env = parent.environment();
        env.put("ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234");
        env.put("ANTIGRAVITY_CSRF_TOKEN", "csrf-waker-val");
        env.put("ANTIGRAVITY_PROJECT_ID", "proj-waker-val");
        env.put("ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString());
        env.put("ANTIGRAVITY_EXTRA_SECRET", "drop-extra");
        env.put("OPERMAND_MASTER_KEY", "drop-master");
        env.put("RUSTC_WRAPPER", "/tmp/drop-rustc");
        env.put("MALLOC_CONF", "prof:true");
        env.put("GRADLE_OPTS", "-showversion");
        env.put("AWS_SECRET_ACCESS_KEY", "drop-aws");
        env.put("GITHUB_TOKEN", "drop-gh");
        env.put("OPENAI_API_KEY", "drop-openai");
        env.put("LC_API_TOKEN", "drop-lc-token");
        env.put("XDG_SECRET_TOKEN", "drop-xdg-secret");
        env.put("XDG_CONFIG_HOME", "/tmp/drop-xdg-config");
        env.put("XDG_DATA_DIRS", "/tmp/drop-xdg-data");
        parent.redirectErrorStream(true);

        Process started = parent.start();
        String output;
        try (InputStream in = started.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(started.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(started.exitValue()).as("probe output: %s", output).isZero();
        assertThat(output.trim()).isEqualTo(
            "RESULT=REQUESTED,CALLS=1,RUN_CALLS=0,"
                + "ENV=LS=127.0.0.1:41234,CSRF=csrf-waker-val,PROJ=proj-waker-val,EXE=" + fakeAgentApi
                + ",EXTRA=null,MASTER=null,RUSTC=null,MALLOC=null,GRADLE=null,AWS=null,GH=null,OPENAI=null"
                + ",LC_TOK=null,XDG_SEC=null,XDG_CFG=null,XDG_DATA=null"
        );

        // Also confirm direct unmodified ProcessCommandRunner wiring executes the wake path cleanly.
        StandardEnvironment directEnv = envOf(Map.of(
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-waker-val",
            "ANTIGRAVITY_PROJECT_ID", "proj-waker-val",
            "ANTIGRAVITY_AGENTAPI_EXE", javaExe
        ));
        CompletionWaker.WakeResult directResult = new CompletionWaker(directEnv, JSON, new ProcessCommandRunner())
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null);
        assertThat(directResult).isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_EXIT_NONZERO"));
    }

    public static final class WakeIntegrationProbeParent {
        static void main(String[] args) throws Exception {
            String javaExe = args[0];
            String classpath = args[1];
            String fakeAgentApi = args[2];
            Path dumpFile = Path.of(args[3]);
            StandardEnvironment env = envOf(Map.of(
                "ANTIGRAVITY_LS_ADDRESS", System.getenv("ANTIGRAVITY_LS_ADDRESS"),
                "ANTIGRAVITY_CSRF_TOKEN", System.getenv("ANTIGRAVITY_CSRF_TOKEN"),
                "ANTIGRAVITY_PROJECT_ID", System.getenv("ANTIGRAVITY_PROJECT_ID"),
                "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi
            ));
            ProcessCommandRunner realRunner = new ProcessCommandRunner();
            List<List<String>> wakeCalls = new ArrayList<>();
            List<List<String>> plainCalls = new ArrayList<>();
            CommandRunner delegating = new CommandRunner() {
                @Override
                public CommandResult run(List<String> command) {
                    plainCalls.add(command);
                    return realRunner.run(List.of(javaExe, "-cp", classpath, WakeEnvDumpChild.class.getName(), dumpFile.toString()));
                }

                @Override
                public CommandResult runForAntigravityWake(List<String> command) {
                    wakeCalls.add(command);
                    return realRunner.runForAntigravityWake(
                        List.of(javaExe, "-cp", classpath, WakeEnvDumpChild.class.getName(), dumpFile.toString())
                    );
                }

                @Override
                public long spawnDetached(List<String> command, Path workingDirectory) {
                    return realRunner.spawnDetached(command, workingDirectory);
                }
            };
            CompletionWaker waker = new CompletionWaker(env, new JsonMapper(), delegating);
            CompletionWaker.WakeResult res = waker.wake("antigravity", SESSION_UUID, RECEIPT_UUID, null);
            List<String> expectedArgs = List.of(
                fakeAgentApi, "agentapi", "send-message", SESSION_UUID, "[opermand:completion:" + RECEIPT_UUID + "]"
            );
            if (wakeCalls.size() != 1 || !wakeCalls.getFirst().equals(expectedArgs)) {
                System.err.println("unexpected wake calls: " + wakeCalls);
                System.exit(2);
            }
            String dumped = Files.readString(dumpFile, StandardCharsets.UTF_8).trim();
            System.out.println("RESULT=" + res.state() + ",CALLS=" + wakeCalls.size() + ",RUN_CALLS=" + plainCalls.size() + ",ENV=" + dumped);
        }
    }

    public static final class WakeEnvDumpChild {
        static void main(String[] args) throws Exception {
            String line = "LS=" + System.getenv("ANTIGRAVITY_LS_ADDRESS")
                + ",CSRF=" + System.getenv("ANTIGRAVITY_CSRF_TOKEN")
                + ",PROJ=" + System.getenv("ANTIGRAVITY_PROJECT_ID")
                + ",EXE=" + System.getenv("ANTIGRAVITY_AGENTAPI_EXE")
                + ",EXTRA=" + System.getenv("ANTIGRAVITY_EXTRA_SECRET")
                + ",MASTER=" + System.getenv("OPERMAND_MASTER_KEY")
                + ",RUSTC=" + System.getenv("RUSTC_WRAPPER")
                + ",MALLOC=" + System.getenv("MALLOC_CONF")
                + ",GRADLE=" + System.getenv("GRADLE_OPTS")
                + ",AWS=" + System.getenv("AWS_SECRET_ACCESS_KEY")
                + ",GH=" + System.getenv("GITHUB_TOKEN")
                + ",OPENAI=" + System.getenv("OPENAI_API_KEY")
                + ",LC_TOK=" + System.getenv("LC_API_TOKEN")
                + ",XDG_SEC=" + System.getenv("XDG_SECRET_TOKEN")
                + ",XDG_CFG=" + System.getenv("XDG_CONFIG_HOME")
                + ",XDG_DATA=" + System.getenv("XDG_DATA_DIRS");
            Files.writeString(Path.of(args[0]), line, StandardCharsets.UTF_8);
        }
    }

    private static CommandRunner fixedRun(CommandRunner.CommandResult result) {
        return new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return result; }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
    }

    private static CommandRunner throwingRun(RuntimeException ex) {
        return new CommandRunner() {
            @Override public CommandResult run(List<String> command) { throw ex; }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
    }
}
