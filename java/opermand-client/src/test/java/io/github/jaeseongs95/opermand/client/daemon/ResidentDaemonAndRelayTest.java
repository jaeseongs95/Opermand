package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.cli.ClientCommand;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.OperationWatcher;
import io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;

class ResidentDaemonAndRelayTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OP_ID = "a".repeat(48);
    private static final String OP_KEY = "daemon_e2e_key_0001";
    private static final String AGY_SESSION = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    private static final String CLAUDE_SESSION = "11111111-2222-4333-8444-555555555555";
    private static final String CODEX_SESSION = "22222222-3333-4444-8555-666666666666";

    private static StandardEnvironment envOf(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }

    @Test
    @DisplayName("ResidentDaemon batches server watch, serves Pattern S1 Antigravity relay, surfaces doctor status, and syncs ack")
    void residentDaemonEndToEndWithAntigravitySidecarRelayAndCli(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path tokenFile = dir.resolve("dev.tok");
        Files.writeString(tokenFile, "device-tok-secret\n", StandardCharsets.UTF_8);

        Path fakeAgentApi = dir.resolve("antigravity-agentapi.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);

        Path watchConfigFile = dir.resolve("completion-watch.json");
        Files.writeString(watchConfigFile, """
            {
              "routes": [
                {
                  "name": "prod",
                  "origin": "https://admin.opermand.test",
                  "tokenFile": "%s",
                  "servers": ["prod_server_mcp"],
                  "tools": ["ssh-approval-bridge_files", "ssh-approval-bridge_submit"]
                }
              ]
            }
            """.formatted(tokenFile.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        WatchRouteConfig routeConfig = WatchRouteConfig.load(watchConfigFile, JSON);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T06:00:00Z"), ZoneOffset.UTC);
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, clock);

        AtomicInteger batchCalls = new AtomicInteger();
        OperationObserver stubObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                throw new AssertionError("Should use watchBatch when supported");
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                throw new AssertionError("Should use watchBatch when supported");
            }

            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                batchCalls.incrementAndGet();
                assertThat(origin.toString()).isEqualTo("https://admin.opermand.test");
                assertThat(authHeader).isEqualTo("Bearer device-tok-secret");
                List<BatchWatchItemResult> results = new ArrayList<>();
                for (BatchWatchTarget target : targets) {
                    results.add(new BatchWatchItemResult(
                        OP_ID,
                        target.operationKey(),
                        "CHANGED",
                        2L,
                        new ObservedOperation(OP_ID, target.operationKey(), "srv-1", "COMPLETED", false, null, 0, false)
                    ));
                }
                return new BatchWatchResult(true, results, false);
            }
        };

        List<List<String>> wakeCommands = new CopyOnWriteArrayList<>();
        CommandRunner fakeRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                wakeCommands.add(command);
                return new CommandResult(0, "{}", "");
            }

            @Override
            public CommandResult run(List<String> command, Set<String> preserveEnvKeys) {
                wakeCommands.add(command);
                return new CommandResult(0, "{}", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new AssertionError("PostToolUse must register with running daemon instead of spawning detached watcher");
            }
        };

        StandardEnvironment agyEnv = envOf(Map.of(
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-secret"
        ));
        CompletionWaker waker = new CompletionWaker(agyEnv, JSON, fakeRunner);
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-daemon-");

        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, stubObserver, waker, inbox, agyEnv, clock, fs, exec, JSON
        ).orElseThrow()) {
            // 1. Antigravity PostToolUse for files(action=copy) registers watch via daemon IPC without spawning detached JVM.
            String hookStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "call_mcp_tool",
                  "tool_input": {
                    "ServerName": "prod_server_mcp",
                    "ToolName": "ssh-approval-bridge_files",
                    "Arguments": {
                      "action": "copy",
                      "operationKey": "%s",
                      "target": "srv-1"
                    }
                  }
                }
                """.formatted(AGY_SESSION, OP_KEY);
            CliOutput hookOut = runCli(
                new String[]{"--host", "antigravity", "--event", "PostToolUse", "--inbox", inboxFile.toString(),
                    "--state-dir", stateDir.toString(), "--watch-config", watchConfigFile.toString()},
                hookStdin, agyEnv, fakeRunner
            );
            assertThat(hookOut.exitCode()).isZero();

            // Wait briefly for daemon watchLoop or drive synchronously via pollOnce.
            daemon.pollOnce(100L);
            assertThat(batchCalls.get()).isGreaterThanOrEqualTo(1);
            List<DaemonStateStore.NoticeEntry> pending = daemon.store().listPending("antigravity", AGY_SESSION, 0L);
            assertThat(pending).hasSize(1);
            String receipt = pending.getFirst().receipt();
            String claim = pending.getFirst().claim();

            // 2. Pattern S1 Sidecar relay claims wake over local IPC and invokes agentapi send-message.
            DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, JSON, fs);
            AntigravitySidecarRelay relay = new AntigravitySidecarRelay(ipcClient, waker, null);
            assertThat(relay.pollOnce()).isTrue();
            assertThat(relay.pollOnce()).isFalse(); // leased / already dispatched -> no double-wake
            assertThat(daemon.isSidecarRelayConnected()).isTrue();
            assertThat(wakeCommands).hasSize(1);
            assertThat(wakeCommands.getFirst()).containsExactly(
                fakeAgentApi.toString(), "agentapi", "send-message", AGY_SESSION, "[opermand:completion:" + receipt + "]"
            );

            // 3. Doctor reports daemonRunning=true, transport, and sidecarRelayConnected=true.
            CliOutput doctorOut = runCli(
                new String[]{"doctor", "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                "", agyEnv, fakeRunner
            );
            assertThat(doctorOut.exitCode()).isZero();
            JsonNode doc = JSON.readTree(doctorOut.stdout());
            assertThat(doc.path("daemonRunning").asBoolean()).isTrue();
            assertThat(doc.path("daemonTransport").asString()).isIn("unix", "loopback");
            assertThat(doc.path("sidecarRelayConnected").asBoolean()).isTrue();

            // 4. Ack via CLI updates both daemon store and legacy inbox mirror.
            CliOutput ackOut = runCli(
                new String[]{"ack", "--host", "antigravity", "--session", AGY_SESSION, "--receipt", receipt, "--claim", claim,
                    "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                "", agyEnv, fakeRunner
            );
            assertThat(ackOut.exitCode()).isZero();
            assertThat(daemon.store().listPending("antigravity", AGY_SESSION, 0L)).isEmpty();
            assertThat(inbox.listPending("antigravity", AGY_SESSION)).isEmpty();
        }
    }

    @Test
    @DisplayName("ResidentDaemon enforces static-trust IPC rejection, falls back to legacy v4.2.2 observe, dispatches Codex --resume, and prevents Claude --wait loops")
    void staticTrustRejectionLegacyFallbackCodexWakeAndClaudeWaitCursor(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state2");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path tokenFile = dir.resolve("test.tok");
        Files.writeString(tokenFile, "test-tok-secret\n", StandardCharsets.UTF_8);

        Path binDir = dir.resolve("bin");
        Files.createDirectories(binDir);
        boolean isWin = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        Path codexBin = binDir.resolve(isWin ? "codex.exe" : "codex");
        Files.writeString(codexBin, "bin", StandardCharsets.UTF_8);

        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("test", "https://test.opermand.test", tokenFile.toString(), null, null, List.of("test_mcp"), List.of()),
            new WatchRouteConfig.Route("prod", "https://prod.opermand.test", tokenFile.toString(), null, null, List.of("prod_mcp"), List.of())
        ), null);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T06:10:00Z"), ZoneOffset.UTC);
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, clock);

        AtomicInteger legacyCalls = new AtomicInteger();
        OperationObserver legacyServerObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                legacyCalls.incrementAndGet();
                return new ObservedOperation(id, null, "srv-2", "DENIED", true, null, -1, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                legacyCalls.incrementAndGet();
                return new ObservedOperation(OP_ID, key, "srv-2", "DENIED", true, null, -1, false);
            }

            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                return new BatchWatchResult(false, List.of(), false); // Simulate <= v4.2.2 server returning 404/405
            }
        };

        CountDownLatch codexWoken = new CountDownLatch(1);
        List<List<String>> codexCmds = new CopyOnWriteArrayList<>();
        CommandRunner codexRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                codexCmds.add(command);
                codexWoken.countDown();
                return new CommandResult(0, "", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new AssertionError("Should not spawn detached");
            }
        };

        StandardEnvironment env = envOf(Map.of("PATH", binDir.toString()));
        CompletionWaker waker = new CompletionWaker(env, JSON, codexRunner);
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-daemon2-");

        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, legacyServerObserver, waker, inbox, env, clock, fs, exec, JSON
        ).orElseThrow()) {
            DaemonIpcClient ipc = new DaemonIpcClient(stateDir, JSON, fs);

            // 1. Static-trust enforcement: reject dynamic origin, tokenFile, tokenEnv, cloudflared, wakeExecutable.
            for (String forbiddenKey : List.of("origin", "tokenFile", "tokenEnv", "cloudflared", "wakeExecutable")) {
                JsonNode bad = ipc.send("register_watch", Map.of(
                    "routeName", "test",
                    "host", "codex",
                    "sessionId", CODEX_SESSION,
                    "requestId", OP_ID,
                    forbiddenKey, "https://attacker.invalid"
                )).orElseThrow();
                assertThat(bad.path("ok").asBoolean()).as("must reject %s", forbiddenKey).isFalse();
            }
            // Unknown route rejected when multiple routes exist.
            JsonNode badRoute = ipc.send("register_watch", Map.of(
                "routeName", "nonexistent",
                "host", "codex",
                "sessionId", CODEX_SESSION,
                "requestId", OP_ID
            )).orElseThrow();
            assertThat(badRoute.path("ok").asBoolean()).isFalse();

            // 2. Register Codex watch -> legacy v4.2.2 fallback delivers DENIED -> dispatches `codex queue ... --resume`.
            JsonNode regCodex = ipc.send("register_watch", Map.of(
                "routeName", "test",
                "host", "codex",
                "sessionId", CODEX_SESSION,
                "requestId", OP_ID
            )).orElseThrow();
            assertThat(regCodex.path("ok").asBoolean()).isTrue();
            daemon.pollOnce(100L);
            assertThat(legacyCalls.get()).isGreaterThanOrEqualTo(1);
            assertThat(codexWoken.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(codexCmds).hasSize(1);
            assertThat(codexCmds.getFirst()).contains("queue", "--thread", CODEX_SESSION, "--resume");

            // 3. Claude Code --wait uses daemon IPC wait_next(afterSeq) and advances cursor so un-ACKed notice does not loop.
            daemon.store().recordTerminalNotice("test", "claude-code", CLAUDE_SESSION, "b".repeat(48), null, "srv-2", "COMPLETED", 0);
            CliOutput firstWait = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "200",
                    "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                "", env, codexRunner
            );
            assertThat(firstWait.exitCode()).isEqualTo(2);
            assertThat(firstWait.stderr()).contains("[Opermand completion notice]");

            // Second --wait without ACK must NOT immediately loop on the same already-surfaced notice.
            CliOutput secondWait = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "50",
                    "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                "", env, codexRunner
            );
            assertThat(secondWait.exitCode()).isZero();
            assertThat(secondWait.stderr()).isBlank();
        }
    }

    @Test
    @DisplayName("OperationWatcher runs a guaranteed final waitMs=0 probe after post-backoff deadline expiry")
    void operationWatcherPerformsFinalZeroWaitProbeAfterDeadline(@TempDir Path dir) {
        Path inboxFile = dir.resolve("watcher-inbox.jsonl");
        final Instant[] now = {Instant.parse("2026-12-04T06:20:00Z")};
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now[0]; }
        };
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, mutableClock);

        AtomicInteger attempts = new AtomicInteger();
        List<Long> observedWaits = new ArrayList<>();
        OperationObserver observer = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                observedWaits.add(waitMs);
                if (attempts.incrementAndGet() == 1) {
                    throw new OperationObserveException(502, "TRANSIENT", true, "gateway hiccup");
                }
                return new ObservedOperation(id, null, "srv-1", "COMPLETED", false, null, 0, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                throw new AssertionError("unused");
            }
        };

        OperationWatcher watcher = new OperationWatcher(observer, mutableClock, ms -> now[0] = now[0].plusMillis(5_000L));
        OperationWatcher.WatchOutcome outcome = watcher.watchUntilTerminal(
            new OperationWatcher.WatchRequest(
                URI.create("https://admin.opermand.test"),
                "Bearer tok",
                "antigravity",
                AGY_SESSION,
                OP_ID,
                null,
                "srv-1",
                null,
                null,
                1_000L,
                2_000L
            ),
            inbox
        );

        assertThat(outcome.reachedTerminal()).isTrue();
        assertThat(outcome.stopReason()).isEqualTo("TERMINAL");
        assertThat(observedWaits).containsExactly(1_000L, 0L);
    }

    private record CliOutput(int exitCode, String stdout, String stderr) {
    }

    private CliOutput runCli(String[] args, String stdin, StandardEnvironment env, CommandRunner runner) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        UploadTransport unusedUpload = new UploadTransport() {
            @Override public io.github.jaeseongs95.opermand.domain.id.ArtifactUuid begin(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.RequestKey operationKey, io.github.jaeseongs95.opermand.domain.file.FileName fileName, long size, io.github.jaeseongs95.opermand.domain.id.Digest sha256) { throw new AssertionError(); }
            @Override public ChunkAck putChunk(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid, int sequence, byte[] bytes, io.github.jaeseongs95.opermand.domain.id.Digest chunkSha256) { throw new AssertionError(); }
            @Override public io.github.jaeseongs95.opermand.domain.id.ArtifactUuid complete(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid) { throw new AssertionError(); }
            @Override public StagedStatus stat(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid) { throw new AssertionError(); }
        };
        OperationObserver unusedObserver = new OperationObserver() {
            @Override public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) { throw new AssertionError(); }
        };
        ClientCommand cmd = new ClientCommand(
            env,
            JSON,
            Clock.fixed(Instant.parse("2026-12-04T06:00:00Z"), ZoneOffset.UTC),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
            unusedUpload,
            unusedObserver,
            new Sha256Digester(),
            runner,
            ms -> {}
        );
        int code = cmd.run(args);
        return new CliOutput(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }
}
