package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;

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
    }

    @Test
    @DisplayName("Wakes idle Antigravity conversation via agentapi only after verifying exact projectId match")
    void wakesAntigravityWithProjectBoundaryCheck(@TempDir Path tempDir) throws Exception {
        Path fakeAgentApi = tempDir.resolve("antigravity-agentapi.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);

        List<List<String>> calls = new ArrayList<>();
        CommandRunner okRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                calls.add(command);
                if (command.contains("get-conversation-metadata")) {
                    return new CommandResult(0,
                        "{\"response\":{\"conversationMetadata\":{\"metadata\":{\"projectId\":\"proj-abc\"}}}}", "");
                }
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
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0)).containsExactly(fakeAgentApi.toString(), "agentapi", "get-conversation-metadata", SESSION_UUID);
        assertThat(calls.get(1)).containsExactly(
            fakeAgentApi.toString(), "agentapi", "send-message", SESSION_UUID, "[opermand:completion:" + RECEIPT_UUID + "]"
        );

        // Project mismatch must NEVER send message
        calls.clear();
        StandardEnvironment mismatchEnv = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-other",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-token-value"
        ));
        assertThat(new CompletionWaker(mismatchEnv, JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_PROJECT_MISMATCH"));
        assertThat(calls).hasSize(1);

        // Missing env or forbidden script extension (.ps1/.cmd) fails closed
        assertThat(new CompletionWaker(envOf(Map.of()), JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_PROJECT_ID_MISSING"));
        Path scriptFile = tempDir.resolve("bad.ps1");
        Files.writeString(scriptFile, "echo hi", StandardCharsets.UTF_8);
        assertThat(new CompletionWaker(env, JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, scriptFile.toString()))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE"));
        StandardEnvironment noLs = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-abc",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString()
        ));
        assertThat(new CompletionWaker(noLs, JSON, okRunner).wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_LS_CONNECTION_MISSING"));
    }

    @Test
    @DisplayName("Wakes idle Codex thread via explicit executable, managed root, or PATH and classifies failures")
    void wakesCodexAcrossLaunchersAndClassifiesFailures(@TempDir Path tempDir) throws Exception {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        Path binDir = tempDir.resolve("bin");
        Files.createDirectories(binDir);
        Path codexBin = binDir.resolve(isWin ? "codex.exe" : "codex");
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
        StandardEnvironment pathEnv = envOf(Map.of("PATH", binDir.toString() + File.pathSeparator + tempDir));
        CompletionWaker.WakeResult res = new CompletionWaker(pathEnv, JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null);
        assertThat(res).isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(calls.get(0)).containsExactly(
            codexBin.toString(), "queue", "--thread", SESSION_UUID, "--message", "[opermand:completion:" + RECEIPT_UUID + "]"
        );

        // 2. CODEX_MANAGED_PACKAGE_ROOT + node
        Path managedRoot = tempDir.resolve("managed");
        Files.createDirectories(managedRoot.resolve("bin"));
        Path codexJs = managedRoot.resolve("bin").resolve("codex.js");
        Files.writeString(codexJs, "console.log('ok')", StandardCharsets.UTF_8);
        Path nodeBin = binDir.resolve(isWin ? "node.exe" : "node");
        Files.writeString(nodeBin, "bin", StandardCharsets.UTF_8);
        calls.clear();
        StandardEnvironment managedEnv = envOf(Map.of(
            "CODEX_MANAGED_PACKAGE_ROOT", managedRoot.toString(),
            "PATH", binDir.toString()
        ));
        assertThat(new CompletionWaker(managedEnv, JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        assertThat(calls.get(0)).containsExactly(
            nodeBin.toString(), codexJs.toString(), "queue", "--thread", SESSION_UUID, "--message", "[opermand:completion:" + RECEIPT_UUID + "]"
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
            @Override public CommandResult run(List<String> command) { throw new IllegalStateException("Command timed out after 15s"); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
        assertThat(new CompletionWaker(pathEnv, JSON, timeoutRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("CODEX_QUEUE_TIMEOUT"));

        // 5. Missing executable
        assertThat(new CompletionWaker(envOf(Map.of()), JSON, okRunner).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
    }

    @Test
    @DisplayName("Classifies Antigravity metadata/send errors and Codex explicit/PATH/exit boundaries")
    void classifiesAntigravityAndCodexErrorBoundaries(@TempDir Path tempDir) throws Exception {
        Path fakeExe = tempDir.resolve("agentapi.exe");
        Files.writeString(fakeExe, "bin", StandardCharsets.UTF_8);
        StandardEnvironment agEnv = envOf(Map.of(
            "ANTIGRAVITY_PROJECT_ID", "proj-1",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeExe.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-val"
        ));

        // Antigravity metadata non-zero, timeout, exec failure, blank/malformed JSON
        assertThat(new CompletionWaker(agEnv, JSON, fixedRun(new CommandRunner.CommandResult(1, "", "err")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_METADATA_EXIT_NONZERO"));
        assertThat(new CompletionWaker(agEnv, JSON, throwingRun(new IllegalStateException("timed out")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_METADATA_TIMEOUT"));
        assertThat(new CompletionWaker(agEnv, JSON, throwingRun(new IllegalStateException("spawn boom")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_METADATA_EXEC_FAILED"));
        assertThat(new CompletionWaker(agEnv, JSON, fixedRun(new CommandRunner.CommandResult(0, "   ", "")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_METADATA_PROJECT_MISSING"));
        assertThat(new CompletionWaker(agEnv, JSON, fixedRun(new CommandRunner.CommandResult(0, "{not-json", "")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_METADATA_PROJECT_MISSING"));
        assertThat(new CompletionWaker(agEnv, JSON, fixedRun(new CommandRunner.CommandResult(0, "{\"response\":{}}", "")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("ANTIGRAVITY_METADATA_PROJECT_MISSING"));

        // Antigravity send-message non-zero, timeout, exec failure
        String validMeta = "{\"response\":{\"conversationMetadata\":{\"metadata\":{\"projectId\":\"proj-1\"}}}}";
        assertThat(new CompletionWaker(agEnv, JSON, secondCallRunner(validMeta, new CommandRunner.CommandResult(2, "", "fail"), null))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_EXIT_NONZERO"));
        assertThat(new CompletionWaker(agEnv, JSON, secondCallRunner(validMeta, null, new IllegalStateException("Command timed out")))
            .wake("antigravity", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unknown("ANTIGRAVITY_SEND_TIMEOUT"));
        assertThat(new CompletionWaker(agEnv, JSON, secondCallRunner(validMeta, null, new IllegalStateException("io fail")))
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
        assertThat(new CompletionWaker(envOf(Map.of("PATH", tempDir.toString(), "path.separator", File.pathSeparator)), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.requested());
        // Invalid managed root containing traversal segment falls closed
        assertThat(new CompletionWaker(envOf(Map.of("CODEX_MANAGED_PACKAGE_ROOT", tempDir.toString() + "/../escape")), JSON,
            fixedRun(new CommandRunner.CommandResult(0, "", ""))).wake("codex", SESSION_UUID, RECEIPT_UUID, null))
            .isEqualTo(CompletionWaker.WakeResult.unavailable("CODEX_EXECUTABLE_MISSING"));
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

    private static CommandRunner secondCallRunner(String firstStdout, CommandRunner.CommandResult secondResult, RuntimeException secondError) {
        return new CommandRunner() {
            private int count = 0;
            @Override public CommandResult run(List<String> command) {
                if (count++ == 0) {
                    return new CommandResult(0, firstStdout, "");
                }
                if (secondError != null) {
                    throw secondError;
                }
                return secondResult;
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        };
    }
}
