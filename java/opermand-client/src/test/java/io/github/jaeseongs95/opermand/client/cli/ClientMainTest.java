package io.github.jaeseongs95.opermand.client.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;

class ClientMainTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T03:15:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("Supports hook record, poll, Claude asyncRewake exit 2, explicit ack, and watch subcommands")
    void hookAndInboxLifecycle(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        StandardEnvironment env = testEnv(Map.of());

        // 1. Record a pending completion notice for Codex.
        InvocationResult rec = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "record", "--host", "codex", "--session", "codex-1", "--request-id", "req-01",
            "--receipt", "r-01", "--claim", "c-01", "--outcome", "COMPLETED"
        );
        assertThat(rec.exitCode).isZero();
        assertThat(rec.out).contains("\"recorded\":true", "\"receipt\":\"r-01\"");

        // 2. Codex hook reads pending notice via stdin session_id without auto-acking.
        byte[] hookStdin = "{\"session_id\":\"codex-1\",\"hook_event_name\":\"PostToolUse\"}".getBytes(StandardCharsets.UTF_8);
        InvocationResult poll1 = invoke(env, new ByteArrayInputStream(hookStdin), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "codex"
        );
        assertThat(poll1.exitCode).isZero();
        assertThat(poll1.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "r-01", "c-01");

        // 3. Explicit ACK marks notice handled; subsequent hook poll is silent.
        InvocationResult ack = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "ack", "--host", "codex", "--session", "codex-1", "--receipt", "r-01", "--claim", "c-01"
        );
        assertThat(ack.exitCode).isZero();
        assertThat(ack.out).contains("\"acked\":true");

        InvocationResult poll2 = invoke(env, new ByteArrayInputStream(hookStdin), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "codex"
        );
        assertThat(poll2.exitCode).isZero();
        assertThat(poll2.out).isBlank();

        // 4. Watch records completion and Claude --wait returns exit 2 with asyncRewake stderr notice.
        InvocationResult watch = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "watch", "req-claude-9", "--notify-hook", "--host", "claude-code", "--session", "cc-9",
            "--receipt", "r-cc-9", "--claim", "c-cc-9"
        );
        assertThat(watch.exitCode).isZero();
        assertThat(watch.out).contains("\"pendingCount\":1");

        InvocationResult wake = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "--host", "claude-code", "--session", "cc-9", "--wait", "--wait-timeout-ms", "100"
        );
        assertThat(wake.exitCode).isEqualTo(2);
        assertThat(wake.err).contains("[Opermand completion notice]", "\"receipt\":\"r-cc-9\"");
    }

    @Test
    @DisplayName("doctor redacts tokens and upload/status delegate cleanly to UploadTransport")
    void doctorUploadAndStatus(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("doc-inbox.jsonl");
        Path sampleFile = tempDir.resolve("payload.bin");
        byte[] content = "opermand-client-payload".getBytes(StandardCharsets.UTF_8);
        Files.write(sampleFile, content);

        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "BRIDGE_DEVICE_TOKEN", "super-secret-token-value"
        ));
        StubTransport transport = new StubTransport();
        transport.expectedDigest = new Sha256Digester().digest(content);
        transport.expectedSize = content.length;

        InvocationResult doctor = invoke(env, InputStream.nullInputStream(), transport,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "doctor"
        );
        assertThat(doctor.exitCode).isZero();
        assertThat(doctor.out).contains("\"ok\":true", "\"tokenConfigured\":true");
        assertThat(doctor.out).doesNotContain("super-secret-token-value");

        InvocationResult upload = invoke(env, InputStream.nullInputStream(), transport,
            "upload", "--file", sampleFile.toString(), "--operation-key", "op-key-1234567890"
        );
        assertThat(upload.exitCode).isZero();
        JsonNode uploadJson = JSON.readTree(upload.out);
        assertThat(uploadJson.path("uuid").stringValue()).isEqualTo(transport.fixedUuid.text());

        InvocationResult status = invoke(env, InputStream.nullInputStream(), transport,
            "status", transport.fixedUuid.text()
        );
        assertThat(status.exitCode).isZero();
        assertThat(status.out).contains("\"state\":\"READY\"", "\"receivedBytes\":" + content.length);
    }

    @Test
    @DisplayName("Rejects unknown hosts, bad flags, and runs Spring non-web Boot CLI cleanly")
    void validationAndBootRunner(@TempDir Path tempDir) {
        StandardEnvironment env = testEnv(Map.of());
        InvocationResult badHost = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", tempDir.resolve("i.jsonl").toString(), "--host", "unknown-host"
        );
        assertThat(badHost.exitCode).isEqualTo(1);
        assertThat(badHost.err).contains("Unsupported hook host");

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int bootCode = new ClientCliRunner(
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {"--inbox", tempDir.resolve("boot.jsonl").toString(), "doctor"});
        assertThat(bootCode).isZero();
        assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("\"ok\":true");
    }

    @Test
    @DisplayName("Supports --help, =value flags, env inbox fallback resolution, hook JSON stdin, and rejects invalid CLI flags/origins")
    void cliFlagsEnvFallbackAndErrorBoundaries(@TempDir Path tempDir) throws Exception {
        StandardEnvironment env = testEnv(Map.of(
            "LOCALAPPDATA", tempDir.resolve("localappdata").toString()
        ));

        InvocationResult help = invoke(env, InputStream.nullInputStream(), new StubTransport(), "--help");
        assertThat(help.exitCode).isZero();
        assertThat(help.out).contains("Usage: opermand-client");

        InvocationResult noArgs = invoke(env, InputStream.nullInputStream(), new StubTransport());
        assertThat(noArgs.exitCode).isEqualTo(1);
        assertThat(noArgs.out).contains("Usage: opermand-client");

        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(), "bogus").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(), "--unknown-flag").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(), "--host").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(), "doctor", "--origin", "ftp://bad").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(), "doctor", "--origin", "https://user@host/path?q=1").exitCode).isEqualTo(1);

        StandardEnvironment xdgEnv = testEnv(Map.of("XDG_STATE_HOME", tempDir.resolve("xdg").toString()));
        InvocationResult xdgDoctor = invoke(xdgEnv, InputStream.nullInputStream(), new StubTransport(), "doctor");
        assertThat(xdgDoctor.exitCode).isZero();
        assertThat(xdgDoctor.out).contains("completion-inbox.jsonl");

        StandardEnvironment homeEnv = testEnv(Map.of("HOME", tempDir.resolve("home").toString()));
        assertThat(invoke(homeEnv, InputStream.nullInputStream(), new StubTransport(), "doctor").exitCode).isZero();

        StandardEnvironment emptyEnv = testEnv(Map.of());
        assertThat(invoke(emptyEnv, InputStream.nullInputStream(), new StubTransport(), "doctor").exitCode).isEqualTo(1);

        Path inboxFile = tempDir.resolve("eq-inbox.jsonl");
        InvocationResult recEq = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile,
            "record", "--host=codex", "--session=s-eq", "--request-id=req-eq", "--target=prod",
            "--receipt=rcpt-eq", "--claim=clm-eq", "--exit-code=1", "--terminal=true", "--wake-executable=ignored"
        );
        assertThat(recEq.exitCode).isZero();

        InvocationResult waitCodex = invoke(env,
            new ByteArrayInputStream("{\"sessionId\":\"s-eq\",\"event\":\"PostToolUse\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex", "--wait", "--wait-timeout-ms=50"
        );
        assertThat(waitCodex.exitCode).isZero();
        assertThat(waitCodex.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "rcpt-eq");

        InvocationResult recClaude = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "watch", "req-c", "--notify-hook", "--host=claude-code", "--session=sc", "--outcome=FAILED"
        );
        assertThat(recClaude.exitCode).isZero();
        InvocationResult wakeClaude = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code", "--event=Stop", "--session=sc", "--wait", "--wait-timeout-ms=50"
        );
        assertThat(wakeClaude.exitCode).isEqualTo(2);
        assertThat(wakeClaude.err).contains("\"event\":\"Stop\"");

        // Claude Code PostToolUse ignores non-Opermand tools and emits notices only for matching MCP tools
        InvocationResult nonOpermandTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"Bash\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(nonOpermandTool.exitCode).isZero();
        assertThat(nonOpermandTool.out).isBlank();

        InvocationResult nonSshMcpTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"toolName\":\"mcp__other__read\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(nonSshMcpTool.exitCode).isZero();
        assertThat(nonSshMcpTool.out).isBlank();

        InvocationResult opermandTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh-approval-bridge__submit\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(opermandTool.exitCode).isZero();
        assertThat(opermandTool.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "req-c");

        InvocationResult badStdin = invoke(env,
            new ByteArrayInputStream("not-json".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=antigravity", "--session=none"
        );
        assertThat(badStdin.exitCode).isEqualTo(1);
        assertThat(badStdin.err).contains("Failed reading/parsing hook stdin context");

        // Piped stream reporting available()==0 before returning valid bytes must still be read
        byte[] zeroAvailPayload = "{\"session_id\":\"s-eq\",\"hook_event_name\":\"Stop\"}".getBytes(StandardCharsets.UTF_8);
        InputStream zeroAvailStream = new InputStream() {
            private int idx = 0;
            @Override public int available() { return 0; }
            @Override public int read() { return idx < zeroAvailPayload.length ? (zeroAvailPayload[idx++] & 0xFF) : -1; }
        };
        InvocationResult zeroAvailHook = invoke(env, zeroAvailStream, new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex"
        );
        assertThat(zeroAvailHook.exitCode).isZero();
        assertThat(zeroAvailHook.out).contains("\"decision\":\"block\"", "rcpt-eq");

        // --token in argv is forbidden; --token-file and --token-stdin work; non-loopback http is rejected
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token=tok-1234567890123456",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        ).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=http://approve.example.test",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        ).exitCode).isEqualTo(1);

        Path tokenFile = tempDir.resolve("device.tok");
        Files.writeString(tokenFile, "file-token-0123456789abcdef\n", StandardCharsets.UTF_8);
        InvocationResult statEq = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=http://127.0.0.1:39125", "--token-file=" + tokenFile,
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(statEq.exitCode).isZero();

        InvocationResult statStdin = invoke(env,
            new ByteArrayInputStream("stdin-token-0123456789abcdef".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token-stdin",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(statStdin.exitCode).isZero();

        // Missing required option, null array elements in args, watch without --wait, and IOException from stdin
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "record", "--host=codex"
        ).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            null, "--help"
        ).exitCode).isZero();
        InvocationResult watchNoWait = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "watch", "req-nowait", "--host=codex", "--session=s-eq"
        );
        assertThat(watchNoWait.exitCode).isZero();
        InputStream failingIn = new InputStream() {
            @Override public int read() throws java.io.IOException { throw new java.io.IOException("broken-pipe"); }
        };
        InvocationResult ioErr = invoke(env, failingIn, new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex"
        );
        assertThat(ioErr.exitCode).isEqualTo(1);
        assertThat(ioErr.err).contains("broken-pipe");

        // autostart CLI dispatch
        Path exePath = tempDir.resolve("bin").resolve("java.exe").toAbsolutePath();
        InvocationResult regAuto = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(),
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) { return 42L; }
            },
            "autostart", "register", "--platform", "windows", "--name", "opermand-watch",
            "--executable", exePath.toString(), "--workdir", tempDir.toAbsolutePath().toString(), "--arg", "watch"
        );
        assertThat(regAuto.exitCode).isZero();
        assertThat(regAuto.out).contains("\"registered\":true", "\"platform\":\"windows\"");

        InvocationResult unregAuto = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(),
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) { return 42L; }
            },
            "autostart", "unregister", "--platform", "linux", "--name", "opermand-watch",
            "--executable", exePath.toString(), "--home", tempDir.toAbsolutePath().toString()
        );
        assertThat(unregAuto.exitCode).isZero();
        assertThat(unregAuto.out).contains("\"unregistered\":true", "\"platform\":\"linux\"");

        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "autostart", "badaction", "--platform", "windows", "--executable", exePath.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "autostart", "register", "--platform", "darwin", "--executable", exePath.toString()).exitCode).isEqualTo(1);

        // Origin & token resolution boundary checks on upload
        Path sampleUpload = tempDir.resolve("sample.bin");
        java.nio.file.Files.writeString(sampleUpload, "payload");
        Path emptyTokFile = tempDir.resolve("empty.tok");
        java.nio.file.Files.writeString(emptyTokFile, "  \n");
        Environment bareEnv = testEnv(Map.of());
        assertThat(invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "https://example.com", "--operation-key", "k1", "--file", sampleUpload.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "https://user:pass@example.com", "--operation-key", "k1", "--file", sampleUpload.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "ftp://example.com", "--operation-key", "k1", "--file", sampleUpload.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "http://[::1]:8080", "--operation-key", "k1", "--file", sampleUpload.toString(),
            "--token-file", emptyTokFile.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "http://[::1]:8080", "--operation-key", "k1", "--file", sampleUpload.toString(),
            "--token-file", tempDir.resolve("missing.tok").toString()).exitCode).isEqualTo(1);
        assertThat(invoke(bareEnv, new ByteArrayInputStream("  ".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
            "upload", "--origin", "https://bridge.internal", "--operation-key", "k1", "--file", sampleUpload.toString(),
            "--token-stdin").exitCode).isEqualTo(1);

        // LOCALAPPDATA default inbox path resolution
        Environment localAppDataEnv = testEnv(Map.of("LOCALAPPDATA", tempDir.resolve("localappdata").toString()));
        assertThat(invoke(localAppDataEnv, InputStream.nullInputStream(), new StubTransport(),
            "watch", "req-none", "--host", "codex", "--session", "s1").exitCode).isZero();
    }

    @Test
    @DisplayName("Server watch mode long-polls until terminal, records notice with summary, and PostToolUse auto-spawns deduplicated watcher without leaking tokens")
    void serverWatchAndPostToolUseAutoSpawn(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("server-watch.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar-placeholder", StandardCharsets.UTF_8);
        String opId = "b".repeat(48);
        String opKey = "auto-watch-key-0001";

        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "BRIDGE_DEVICE_TOKEN", "secret-device-token-never-in-argv",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        // 1. Server watch mode transitions pending -> failed (exitCode=2) and records into inbox
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        io.github.jaeseongs95.opermand.client.watch.OperationObserver observer =
            new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                @Override
                public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                    assertThat(auth).isEqualTo("Bearer secret-device-token-never-in-argv");
                    if (polls.getAndIncrement() == 0) {
                        return new ObservedOperation(opId, opKey, "prod", "pending", null, null, null, true);
                    }
                    return new ObservedOperation(opId, opKey, "prod", "failed", true, "NON_ZERO_EXIT", 2, false);
                }

                @Override
                public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                    return observeById(origin, auth, opId, waitMs);
                }
            };

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ClientCommand watchCmd = new ClientCommand(
            env,
            JSON,
            FIXED_CLOCK,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(),
            new StubTransport(),
            observer,
            new Sha256Digester(),
            new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
            ms -> {}
        );
        int watchExit = watchCmd.run(new String[] {
            "--inbox", inboxFile.toString(),
            "watch", opId, "--host", "claude-code", "--session", "cc-live", "--poll-wait-ms", "5000"
        });
        assertThat(watchExit).isZero();
        String watchOut = outBuf.toString(StandardCharsets.UTF_8);
        assertThat(watchOut).contains("\"mode\":\"server\"", "\"reachedTerminal\":true", "\"outcome\":\"FAILED\"", "\"exitCode\":2");
        assertThat(watchOut).contains("Call observe(id=" + opId + ", includeOutput=true)");
        assertThat(watchOut).doesNotContain("secret-device-token-never-in-argv");

        // Claude --wait hook immediately wakes with exit code 2
        InvocationResult wake = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "claude-code", "--session", "cc-live", "--wait", "--wait-timeout-ms", "100"
        );
        assertThat(wake.exitCode).isEqualTo(2);
        assertThat(wake.err).contains("\"outcome\":\"FAILED\"", "\"summary\":");

        // 2. PostToolUse hook auto-spawns detached watcher for pending submit response (and Antigravity call_mcp_tool)
        java.util.List<java.util.List<String>> spawnedCommands = new java.util.ArrayList<>();
        long currentPid = ProcessHandle.current().pid();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recordingRunner =
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override
                public CommandResult run(java.util.List<String> command) {
                    return new CommandResult(0, "", "");
                }

                @Override
                public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                    spawnedCommands.add(command);
                    return currentPid;
                }
            };

        String submitHookStdin = """
            {
              "session_id": "agy-1",
              "hook_event_name": "PostToolUse",
              "tool_name": "call_mcp_tool",
              "tool_input": {"ServerName": "prod_server_mcp", "ToolName": "ssh-approval-bridge_submit"},
              "tool_response": {
                "content": [
                  {"type": "text", "text": "{\\"contractVersion\\":\\"3.0\\",\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"operationKey\\":\\"%s\\",\\"targetId\\":\\"default\\",\\"state\\":\\"pending\\"},\\"error\\":null}"}
                ]
              }
            }
            """.formatted(opId, opKey);

        InvocationResult post1 = invokeWithRunner(env,
            new ByteArrayInputStream(submitHookStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity"
        );
        assertThat(post1.exitCode).isZero();
        assertThat(spawnedCommands).hasSize(1);
        assertThat(spawnedCommands.get(0)).contains("watch", opId, "--host", "antigravity", "--session", "agy-1", "--origin", "https://approve.example.test");
        assertThat(String.join(" ", spawnedCommands.get(0))).doesNotContain("secret-device-token-never-in-argv", "--token");

        // Second PostToolUse for same pending op does NOT spawn duplicate watcher because PID is alive
        InvocationResult post2 = invokeWithRunner(env,
            new ByteArrayInputStream(submitHookStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity"
        );
        assertThat(post2.exitCode).isZero();
        assertThat(spawnedCommands).hasSize(1);

        // Terminal operation response does NOT spawn watcher
        String terminalHookStdin = """
            {
              "session_id": "agy-2",
              "hook_event_name": "PostToolUse",
              "tool_name": "mcp__ssh-approval-bridge__observe",
              "tool_response": {
                "structuredContent": {"ok": true, "data": {"id": "%s", "state": "completed"}}
              }
            }
            """.formatted("c".repeat(48));
        InvocationResult postTerminal = invokeWithRunner(env,
            new ByteArrayInputStream(terminalHookStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "codex"
        );
        assertThat(postTerminal.exitCode).isZero();
        assertThat(spawnedCommands).hasSize(1);
    }

    @Test
    @DisplayName("Supports real Antigravity camelCase PostToolUse by operationKey and injectSteps/Stop output contracts")
    void handlesAntigravityRealHookInputAndOutputContracts(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "OPERMAND_DEVICE_TOKEN", "secret-ag-device-token",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        java.util.List<java.util.List<String>> spawned = new java.util.ArrayList<>();
        long currentPid = ProcessHandle.current().pid();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recordingRunner =
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override
                public CommandResult run(java.util.List<String> command) {
                    return new CommandResult(0, "", "");
                }

                @Override
                public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                    spawned.add(command);
                    return currentPid;
                }
            };

        String convId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        String opKeyObj = "ag-live-submit-obj-0001";
        String opKeyStr = "ag-live-submit-str-0002";
        String opKeyEager = "ag-live-submit-egr-0003";

        // 1. Real Antigravity PostToolUse with object Arguments and NO tool_response
        String agPostObj = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_01",
                "name": "call_mcp_tool",
                "args": {
                  "ServerName": "test_server_mcp",
                  "ToolName": "ssh-test_submit",
                  "Arguments": {
                    "kind": "command",
                    "command": "echo ok",
                    "operationKey": "%s",
                    "target": "default"
                  }
                }
              }
            }
            """.formatted(convId, opKeyObj);
        InvocationResult r1 = invokeWithRunner(env,
            new ByteArrayInputStream(agPostObj.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        );
        assertThat(r1.exitCode).isZero();
        assertThat(r1.out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(1);
        assertThat(spawned.get(0)).contains("watch", "--host", "antigravity", "--session", convId, "--operation-key", opKeyObj, "--target", "default");

        // Duplicate call with same operationKey does not respawn while PID is alive
        InvocationResult r1Dup = invokeWithRunner(env,
            new ByteArrayInputStream(agPostObj.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        );
        assertThat(r1Dup.exitCode).isZero();
        assertThat(r1Dup.out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(1);

        // 2. Real Antigravity PostToolUse with JSON-string Arguments
        String agPostStr = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_02",
                "name": "call_mcp_tool",
                "args": {
                  "ServerName": "prod_server_mcp",
                  "ToolName": "ssh-approval-bridge_submit",
                  "Arguments": "{\\"operationKey\\":\\"%s\\",\\"target\\":\\"prod-a\\"}"
                }
              }
            }
            """.formatted(convId, opKeyStr);
        InvocationResult r2 = invokeWithRunner(env,
            new ByteArrayInputStream(agPostStr.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        );
        assertThat(r2.exitCode).isZero();
        assertThat(r2.out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(2);
        assertThat(spawned.get(1)).contains("--operation-key", opKeyStr, "--target", "prod-a");

        // 3. Eager MCP tool (mcp:<server>:<tool>) with operationKey directly under toolCall.args
        String agPostEager = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_03",
                "name": "mcp:test_server_mcp:ssh-test_submit",
                "args": {
                  "operationKey": "%s"
                }
              }
            }
            """.formatted(convId, opKeyEager);
        InvocationResult r3 = invokeWithRunner(env,
            new ByteArrayInputStream(agPostEager.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        );
        assertThat(r3.exitCode).isZero();
        assertThat(r3.out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(3);
        assertThat(spawned.get(2)).contains("--operation-key", opKeyEager);

        // 4. Failed tool call (error present) or non-submit observe call must NOT spawn watcher
        String agPostErr = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "error": "HTTP 502",
              "toolCall": {
                "id": "toolu_04",
                "name": "call_mcp_tool",
                "args": {"ServerName": "test_server_mcp", "ToolName": "ssh-test_submit", "Arguments": {"operationKey": "ag-live-submit-err-0004"}}
              }
            }
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(agPostErr.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        ).out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(3);

        String agPostObserve = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_05",
                "name": "call_mcp_tool",
                "args": {"ServerName": "test_server_mcp", "ToolName": "ssh-test_observe", "Arguments": {"operationKey": "ag-live-observe-ign-0005"}}
              }
            }
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(agPostObserve.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        ).out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(3);

        // 5. Empty inbox PreInvocation and Stop both emit valid empty JSON {}
        String preStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"PreInvocation\"}";
        InvocationResult emptyPre = invoke(env, new ByteArrayInputStream(preStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PreInvocation");
        assertThat(emptyPre.exitCode).isZero();
        assertThat(emptyPre.out.trim()).isEqualTo("{}");

        String stopStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"continuationActive\":false}";
        InvocationResult emptyStop = invoke(env, new ByteArrayInputStream(stopStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(emptyStop.exitCode).isZero();
        assertThat(emptyStop.out.trim()).isEqualTo("{}");

        // 6. Record a terminal notice for conversationId -> PreInvocation injects systemMessage, Stop continues once, Stop with continuationActive=true yields {}
        String opId = "f".repeat(48);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "antigravity", "--session", convId,
            "--request-id", opId, "--operation-key", opKeyObj, "--target", "default",
            "--receipt", "rcpt-ag-1", "--claim", "clm-ag-1", "--outcome", "COMPLETED", "--exit-code", "0"
        ).exitCode).isZero();

        InvocationResult preWithNotice = invoke(env, new ByteArrayInputStream(preStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PreInvocation");
        assertThat(preWithNotice.exitCode).isZero();
        JsonNode preJson = JSON.readTree(preWithNotice.out);
        assertThat(preJson.path("injectSteps").isArray()).isTrue();
        String sysMsg = preJson.path("injectSteps").get(0).path("systemMessage").path("systemMessage").stringValue();
        assertThat(sysMsg)
            .contains("[Opermand completion notice]", opId, opKeyObj, "COMPLETED", "exitCode=0", "rcpt-ag-1", "clm-ag-1", convId);

        InvocationResult stopContinue = invoke(env, new ByteArrayInputStream(stopStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(stopContinue.exitCode).isZero();
        JsonNode stopJson = JSON.readTree(stopContinue.out);
        assertThat(stopJson.path("decision").stringValue()).isEqualTo("continue");
        assertThat(stopJson.path("reason").stringValue()).contains("[Opermand completion notice]", opId, "rcpt-ag-1");

        String stopContTrue = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"continuationActive\":true}";
        InvocationResult stopGuard = invoke(env, new ByteArrayInputStream(stopContTrue.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(stopGuard.exitCode).isZero();
        assertThat(stopGuard.out.trim()).isEqualTo("{}");

        // 7. Antigravity PostInvocation suppresses duplicate injection; Stop guards USER_CANCELED / fullyIdle=false / error
        String postInvStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"PostInvocation\"}";
        assertThat(invoke(env, new ByteArrayInputStream(postInvStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostInvocation").out.trim())
            .isEqualTo("{}");
        String stopCanceled = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"terminationReason\":\"USER_CANCELED\"}";
        assertThat(invoke(env, new ByteArrayInputStream(stopCanceled.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop").out.trim())
            .isEqualTo("{}");
        String stopNotIdle = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"fullyIdle\":false}";
        assertThat(invoke(env, new ByteArrayInputStream(stopNotIdle.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop").out.trim())
            .isEqualTo("{}");

        // 8. --wake-executable propagates to detached watcher and invalid operationKey is ignored
        Path wakeBin = tempDir.resolve("wake-bin.exe");
        Files.writeString(wakeBin, "bin", StandardCharsets.UTF_8);
        String agPostWake = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_06",
                "name": "call_mcp_tool",
                "args": {"ServerName": "test_server_mcp", "ToolName": "ssh-test_submit", "Arguments": {"operationKey": "ag-live-wake-prop-0006"}}
              }
            }
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(agPostWake.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse", "--wake-executable", wakeBin.toString()
        ).exitCode).isZero();
        assertThat(spawned).hasSize(4);
        assertThat(spawned.get(3)).contains("--wake-executable", wakeBin.toString());

        String shortKeyPost = """
            {"conversationId":"%s","hookEventName":"PostToolUse","toolCall":{"name":"call_mcp_tool","args":{"ServerName":"test_server_mcp","ToolName":"ssh-test_submit","Arguments":{"operationKey":"too-short"}}}}
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(shortKeyPost.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        ).out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(4);

        // 9. Codex/Claude Stop with stop_hook_active=true outputs nothing (loop guard)
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", convId,
            "--request-id", opId, "--receipt", "rcpt-cx-1", "--claim", "clm-cx-1", "--outcome", "DENIED", "--exit-code", "-1"
        ).exitCode).isZero();
        String cxStopBlocked = "{\"session_id\":\"" + convId + "\",\"hook_event_name\":\"Stop\",\"stop_hook_active\":true}";
        assertThat(invoke(env, new ByteArrayInputStream(cxStopBlocked.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex").out).isBlank();
        String cxUps = "{\"session_id\":\"" + convId + "\",\"hook_event_name\":\"UserPromptSubmit\"}";
        InvocationResult cxUpsRes = invoke(env, new ByteArrayInputStream(cxUps.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(cxUpsRes.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"UserPromptSubmit\"", "DENIED", "rcpt-cx-1");
    }

    @Test
    @DisplayName("Covers doctor route/daemon status, watch --route validation, autostart register/unregister, waiter PID slot, and daemon-backed ack")
    void doctorWatchRouteAutostartAndDaemonAckBoundaries(@TempDir Path tempDir) throws Exception {
        Path stateDir = tempDir.resolve("state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path tokFile = tempDir.resolve("prod.tok");
        Files.writeString(tokFile, "prod-secret-tok\n", StandardCharsets.UTF_8);
        Path fakeCf = tempDir.resolve("cloudflared.exe");
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);

        Path watchCfg = tempDir.resolve("watch-routes.json");
        Files.writeString(watchCfg, """
            {
              "routes": [
                {
                  "name": "prod",
                  "origin": "https://prod.example.test",
                  "tokenFile": "%s",
                  "cloudflared": "%s",
                  "mcpServers": ["prod_server_mcp"]
                },
                {
                  "name": "missing-tok",
                  "origin": "https://missing.example.test",
                  "tokenEnv": "UNSET_ROUTE_TOKEN",
                  "mcpServers": ["missing_mcp"]
                }
              ]
            }
            """.formatted(
                tokFile.toString().replace("\\", "\\\\"),
                fakeCf.toString().replace("\\", "\\\\")
            ), StandardCharsets.UTF_8);

        StandardEnvironment env = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "HOME", tempDir.toString()
        ));

        // 1. watch --route error boundaries
        assertThat(invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
            "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(), "--route", "prod"
        ).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(),
            "--watch-config", watchCfg.toString(), "--route", "unknown"
        ).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(),
            "--watch-config", watchCfg.toString(), "--route", "missing-tok"
        ).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "watch", "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString()
        ).exitCode).isEqualTo(1);

        // 2. autostart register & unregister on windows/linux and invalid action/platform refusals
        java.util.List<java.util.List<String>> cmds = new java.util.ArrayList<>();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner mockRunner = new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
            @Override
            public CommandResult run(java.util.List<String> command) {
                cmds.add(command);
                return new CommandResult(0, "ok", "");
            }

            @Override
            public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                cmds.add(command);
                return 4242L;
            }
        };
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "register", "--platform", "windows", "--executable", fakeJar.toString(), "--name", "opermand-daemon"
        ).exitCode).isZero();
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "unregister", "--platform", "windows", "--executable", fakeJar.toString(), "--name", "opermand-daemon"
        ).exitCode).isZero();
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "register", "--platform", "linux", "--executable", fakeJar.toString(), "--workdir", tempDir.toString()
        ).exitCode).isZero();
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "invalid", "--platform", "windows", "--executable", fakeJar.toString()
        ).exitCode).isEqualTo(1);
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "register", "--platform", "beos", "--executable", fakeJar.toString()
        ).exitCode).isEqualTo(1);

        // 3. SessionStart skips launch cleanly when running unpacked classes (no JAR), auto-launches when JAR exists, and skips when daemon is running
        String sessStart = "{\"session_id\":\"s-auto\",\"hook_event_name\":\"SessionStart\"}";
        assertThat(invokeWithRunner(testEnv(Map.of("HOME", tempDir.toString())),
            new ByteArrayInputStream(sessStart.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), mockRunner,
            "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(), "--watch-config", watchCfg.toString(), "--host", "codex"
        ).exitCode).isZero();
        int beforeCmds = cmds.size();
        assertThat(invokeWithRunner(env, new ByteArrayInputStream(sessStart.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), mockRunner,
            "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(), "--watch-config", watchCfg.toString(), "--host", "codex"
        ).exitCode).isZero();
        assertThat(cmds.size()).isGreaterThan(beforeCmds);

        // Start a real in-process ResidentDaemon and test doctor + daemon-only ack + PostToolUse daemon watch registration
        io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig loadedCfg =
            io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig.load(watchCfg, JSON);
        io.github.jaeseongs95.opermand.client.watch.OperationObserver stubObs = new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
            @Override
            public ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs) {
                return new ObservedOperation(requestId, null, "srv-1", "RUNNING", null, null, null, true);
            }

            @Override
            public ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs) {
                return new ObservedOperation("b".repeat(48), operationKey, "srv-1", "RUNNING", null, null, null, true);
            }
        };
        org.springframework.core.task.SimpleAsyncTaskExecutor exec = new org.springframework.core.task.SimpleAsyncTaskExecutor("cli-daemon-");
        try (io.github.jaeseongs95.opermand.client.daemon.ResidentDaemon daemon =
                 io.github.jaeseongs95.opermand.client.daemon.ResidentDaemon.tryStart(
                     stateDir, loadedCfg, stubObs,
                     new io.github.jaeseongs95.opermand.client.watch.CompletionWaker(env, JSON, mockRunner),
                     null, env, FIXED_CLOCK, new io.github.jaeseongs95.opermand.client.daemon.SafeFilesystem(), exec, JSON
                 ).orElseThrow()) {

            InvocationResult docLive = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(),
                "--watch-config", watchCfg.toString(), "--cloudflared", fakeCf.toString(), "--host", "antigravity", "doctor"
            );
            assertThat(docLive.exitCode).isZero();
            JsonNode docJson = JSON.readTree(docLive.out);
            assertThat(docJson.path("daemonRunning").asBoolean()).isTrue();
            assertThat(docJson.path("routes")).hasSize(2);
            assertThat(docJson.path("routes").get(0).path("tokenConfigured").asBoolean()).isTrue();
            assertThat(docJson.path("routes").get(1).path("tokenConfigured").asBoolean()).isFalse();

            // Record notice directly in daemon store (not in legacy file inbox) and ack via CLI
            io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.RecordOutcome rec =
                daemon.store().recordTerminalNotice("prod", "codex", "s-daemon", "c".repeat(48), null, "srv-1", "COMPLETED", 0);
            InvocationResult ackRes = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(),
                "ack", "--host", "codex", "--session", "s-daemon",
                "--receipt", rec.notice().receipt(), "--claim", rec.notice().claim()
            );
            assertThat(ackRes.exitCode).isZero();
            assertThat(ackRes.out).contains("\"acked\":true");
        }
    }

    @Test
    @DisplayName("Covers hook tool_response envelope variants, token source validation, origin guards, waiter PID slots, and custom event output")
    void hookEnvelopesTokenSourcesWaiterSlotsAndCustomEventBoundaries(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("env-state").resolve("completion-inbox.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Path goodTok = tempDir.resolve("good.tok");
        Files.writeString(goodTok, "file-tok-123\n", StandardCharsets.UTF_8);
        Path emptyTok = tempDir.resolve("empty.tok");
        Files.writeString(emptyTok, "   \n", StandardCharsets.UTF_8);

        java.util.List<java.util.List<String>> spawned = new java.util.ArrayList<>();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recRunner = new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
            @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                spawned.add(command);
                return 7000L + spawned.size();
            }
        };

        // 1. Token resolution boundaries: --token-file (valid/empty/missing), --token-stdin (valid/empty), --token-env (valid/invalid/unset)
        StandardEnvironment env = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "http://127.0.0.1:8080",
            "MY_CUSTOM_TOK", "env-tok-val"
        ));
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-file", goodTok.toString()).out).contains("\"tokenConfigured\":true");
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-file", emptyTok.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-file", tempDir.resolve("missing.tok").toString()).exitCode).isEqualTo(1);
        assertThat(invoke(env, new ByteArrayInputStream("stdin-tok-1\n".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-stdin").out).contains("\"tokenConfigured\":true");
        assertThat(invoke(env, new ByteArrayInputStream("  \n".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-stdin").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-env", "MY_CUSTOM_TOK").out).contains("\"tokenConfigured\":true");
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-env", "UNSET_VAR").out).contains("\"tokenConfigured\":false");
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-env", "bad-var-name").exitCode).isEqualTo(1);

        // 2. Origin boundaries: localhost, [::1], remote http rejected, https missing host rejected, fragment rejected
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http://localhost:8080").exitCode).isZero();
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http://[::1]:8080").exitCode).isZero();
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http://remote.example.test").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "https:///no-host").exitCode).isEqualTo(1);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "https://portal.example.test#frag").exitCode).isEqualTo(1);

        // 3. Hook tool_response envelope variants: stringified JSON, structuredContent.data.request, content[].text, and ignored non-pending/invalid shapes
        String id1 = "1".repeat(48);
        String id2 = "2".repeat(48);
        String id3 = "3".repeat(48);
        StandardEnvironment watchEnv = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok-1"
        ));
        String stringResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"mcp_portal:submit","tool_response":"{\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"state\\":\\"PENDING\\",\\"targetId\\":\\"srv-1\\"}}"}
            """.formatted(id1);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(stringResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();

        String structResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"mcp:opermand/files","tool_result":{"structuredContent":{"ok":true,"data":{"request":{"id":"%s","state":"PENDING","operationKey":"struct_op_key_0001"}}}}}
            """.formatted(id2);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(structResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();

        String contentTextResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"server_name":"portal_srv","tool_name":"opermand.submit"},"response":{"content":[{"type":"text","text":"{\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"state\\":\\"RUNNING\\"}}"}]}}
            """.formatted(id3);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(contentTextResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();
        assertThat(spawned).hasSize(3);

        // Ignored responses: ok:false, terminal COMPLETED, invalid state, bad id, non-object array -> no new watch spawned
        for (String ignored : java.util.List.of(
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":false,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"PENDING\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"COMPLETED\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"BOGUS_STATE\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"short\",\"state\":\"PENDING\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":[1,2,3]}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{}}"
        )) {
            assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(ignored.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();
        }
        assertThat(spawned).hasSize(3);

        // 4. Custom non-standard hook event emits generic JSON notices payload & corrupt/live waiter slot PID handling
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-custom",
            "--request-id", id1, "--receipt", "r-cust", "--claim", "c-cust"
        ).exitCode).isZero();
        InvocationResult customEvent = invoke(watchEnv,
            new ByteArrayInputStream("{\"session_id\":\"s-custom\",\"hook_event_name\":\"Notification\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(customEvent.exitCode).isZero();
        assertThat(customEvent.out).contains("\"host\":\"codex\"", "\"event\":\"Notification\"", "\"notices\"");

        // Pre-populate waiter PID file with parent process PID (alive, != current PID) -> --wait skips cleanly; corrupt PID file is overwritten
        String hash = new Sha256Digester().digestUtf8("claude-code|s-wait-slot").hex().substring(0, 24);
        Path waiterPid = inboxFile.getParent().resolve("waiters").resolve("wait-" + hash + ".pid");
        Files.createDirectories(waiterPid.getParent());
        long parentPid = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(-1L);
        if (parentPid > 0L) {
            Files.writeString(waiterPid, Long.toString(parentPid), StandardCharsets.UTF_8);
            InvocationResult skippedWait = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "--inbox", inboxFile.toString(), "--host", "claude-code", "--session", "s-wait-slot", "--wait", "--wait-timeout-ms", "100");
            assertThat(skippedWait.exitCode).isZero();
            assertThat(Files.readString(waiterPid, StandardCharsets.UTF_8).trim()).isEqualTo(Long.toString(parentPid));
        }
        Files.writeString(waiterPid, "not-a-pid", StandardCharsets.UTF_8);
        InvocationResult corruptPidWait = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "claude-code", "--session", "s-wait-slot", "--wait", "--wait-timeout-ms", "20");
        assertThat(corruptPidWait.exitCode).isZero();
        assertThat(Files.exists(waiterPid)).isFalse();

        // 5. CLI/flag/subcommand error boundaries: --token forbidden, unknown flag, missing flag value,
        // --token-stdin in hook mode, --wait without session, relay unsupported host, autostart validation,
        // watch --route without config / unknown route, and default inbox env resolution order.
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--token", "leaked").exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--no-such-flag").exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--origin").exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "--host", "codex", "--token-stdin", "--inbox", inboxFile.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "--host", "claude-code", "--wait", "--wait-timeout-ms", "10", "--inbox", inboxFile.toString()).exitCode).isZero();
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "relay", "--host", "codex", "--inbox", inboxFile.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "autostart", "badaction", "--platform", "linux", "--executable", fakeJar.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "autostart", "register", "--platform", "solaris", "--executable", fakeJar.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "watch", id1, "--host", "codex", "--session", "s-r", "--route", "prod", "--inbox", inboxFile.toString()).exitCode).isEqualTo(1);

        Path cfgFile = tempDir.resolve("routes-bound.json");
        Files.writeString(cfgFile, "{\"routes\":[{\"name\":\"prod\",\"origin\":\"https://prod.example.test\",\"tokenEnv\":\"MISSING_PROD_TOK\"}]}", StandardCharsets.UTF_8);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "watch", id1, "--host", "codex", "--session", "s-r", "--watch-config", cfgFile.toString(), "--route", "unknown", "--inbox", inboxFile.toString()).exitCode).isEqualTo(1);
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "watch", id1, "--host", "codex", "--session", "s-r", "--watch-config", cfgFile.toString(), "--route", "prod", "--inbox", inboxFile.toString()).exitCode).isEqualTo(1);

        // Origin rejections: userinfo, query string, non-http scheme
        for (String badOrigin : java.util.List.of(
            "https://user:pass@portal.example.test",
            "https://portal.example.test?a=1",
            "ftp://127.0.0.1:21"
        )) {
            assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--origin", badOrigin).exitCode).isEqualTo(1);
        }

        // Default inbox path fallback order: LOCALAPPDATA -> XDG_STATE_HOME -> HOME -> error when all absent
        assertThat(invoke(testEnv(Map.of("LOCALAPPDATA", tempDir.resolve("lad").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertThat(invoke(testEnv(Map.of("XDG_STATE_HOME", tempDir.resolve("xdg").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertThat(invoke(testEnv(Map.of("HOME", tempDir.resolve("home").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertThat(invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
            "doctor").exitCode).isEqualTo(1);
    }

    private static StandardEnvironment testEnv(Map<String, Object> properties) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return env;
    }

    private static InvocationResult invoke(Environment env, InputStream in, UploadTransport transport, String... args) {
        return invokeWithRunner(env, in, transport, new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(), args);
    }

    private static InvocationResult invokeWithRunner(
        Environment env,
        InputStream in,
        UploadTransport transport,
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner runner,
        String... args
    ) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ClientCommand cmd = new ClientCommand(
            env,
            JSON,
            FIXED_CLOCK,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            in,
            transport,
            new Sha256Digester(),
            runner
        );
        int code = cmd.run(args);
        return new InvocationResult(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private record InvocationResult(int exitCode, String out, String err) {
    }

    private static final class StubTransport implements UploadTransport {
        final ArtifactUuid fixedUuid = ArtifactUuid.parse("12345678-1234-4234-8234-123456789abc");
        Digest expectedDigest;
        long expectedSize;

        @Override
        public ArtifactUuid begin(URI adminOrigin, String auth, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
            return fixedUuid;
        }

        @Override
        public ChunkAck putChunk(URI adminOrigin, String auth, ArtifactUuid uuid, int sequence, byte[] bytes, Digest chunkSha256) {
            return new ChunkAck(uuid, 1, bytes.length);
        }

        @Override
        public ArtifactUuid complete(URI adminOrigin, String auth, ArtifactUuid uuid) {
            return uuid;
        }

        @Override
        public StagedStatus stat(URI adminOrigin, String auth, ArtifactUuid uuid) {
            return new StagedStatus(uuid, "READY", expectedSize, expectedSize, expectedDigest);
        }
    }
}
