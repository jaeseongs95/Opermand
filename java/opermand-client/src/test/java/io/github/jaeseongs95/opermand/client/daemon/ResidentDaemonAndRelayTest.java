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

    @Test
    @DisplayName("Claude --wait loops across multiple daemon wait_next slices, matches mcp_server.name & Codex '-'->'_', and isolates route tokens")
    void claudeMultiSliceWaitMcpServerMetaCodexNormalizedMatchAndRouteTokenIsolation(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state3");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path validTok = dir.resolve("valid.tok");
        Files.writeString(validTok, "valid-route-token\n", StandardCharsets.UTF_8);
        Path missingTok = dir.resolve("missing.tok");

        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("test", "https://test.opermand.test", validTok.toString(), null, null, List.of("ssh-test-mcp"), List.of()),
            new WatchRouteConfig.Route("isolated", "https://isolated.opermand.test", missingTok.toString(), null, null, List.of("ssh-isolated-mcp"), List.of())
        ), null);

        // Codex CDX-14 normalizes '-' -> '_' in mcp__<server>__<tool>: must match "ssh-test-mcp"
        assertThat(routeConfig.matchTool("mcp__ssh_test_mcp__submit", null, null))
            .isPresent()
            .get()
            .extracting(WatchRouteConfig.Route::name)
            .isEqualTo("test");

        Clock clock = Clock.systemUTC();
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, clock);

        AtomicInteger isolatedObserverCalls = new AtomicInteger();
        OperationObserver observer = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                if (origin.toString().contains("isolated")) {
                    isolatedObserverCalls.incrementAndGet();
                }
                return new ObservedOperation(id, null, "srv-1", "PENDING", false, null, null, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                return new ObservedOperation(OP_ID, key, "srv-1", "PENDING", false, null, null, false);
            }

            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                if (origin.toString().contains("isolated")) {
                    isolatedObserverCalls.incrementAndGet();
                }
                return new BatchWatchResult(true, List.of(), false);
            }
        };

        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { throw new AssertionError("Should register with daemon"); }
        };

        // Even with global OPERMAND_DEVICE_TOKEN set, "isolated" route with missing tokenFile must NOT leak global token.
        StandardEnvironment env = envOf(Map.of("OPERMAND_DEVICE_TOKEN", "global-fallback-secret"));
        CompletionWaker waker = new CompletionWaker(env, JSON, noopRunner);
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-daemon3-");

        Path watchConfigFile = dir.resolve("watch3.json");
        Files.writeString(watchConfigFile, """
            {
              "routes": [
                {
                  "name": "test",
                  "origin": "https://test.opermand.test",
                  "tokenFile": "%s",
                  "servers": ["ssh-test-mcp"],
                  "tools": []
                }
              ]
            }
            """.formatted(validTok.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, observer, waker, inbox, env, clock, fs, exec, JSON
        ).orElseThrow()) {
            // 1. Explicit tokenFile missing -> must NOT call observer with OPERMAND_DEVICE_TOKEN
            daemon.store().registerWatch("isolated", "codex", CODEX_SESSION, OP_ID, null, "srv-1");
            daemon.pollOnce(20L);
            assertThat(isolatedObserverCalls.get()).isZero();

            // 2. Claude Code v2.1.274+ object mcp_server.name registers watch on "test" route
            String claudePostToolStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__alias__submit",
                  "mcp_server": { "name": "ssh-test-mcp", "source": "user" },
                  "tool_input": { "operationKey": "claude_mcp_meta_key_0001", "target": "srv-1" }
                }
                """.formatted(CLAUDE_SESSION);
            CliOutput postOut = runCliWithSlice(
                new String[]{"--host", "claude-code", "--inbox", inboxFile.toString(),
                    "--state-dir", stateDir.toString(), "--watch-config", watchConfigFile.toString()},
                claudePostToolStdin, env, noopRunner, 30L
            );
            assertThat(postOut.exitCode()).isZero();
            assertThat(daemon.store().hasActiveWatchesForSession("claude-code", CLAUDE_SESSION)).isTrue();

            // 3. Multi-slice wait_next: slice=25ms, total wait=1500ms; record terminal notice after ~90ms (> 3 slices)
            java.util.concurrent.CompletableFuture<CliOutput> waiterFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                runCliWithSlice(
                    new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "1500",
                        "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                    "", env, noopRunner, 25L
                )
            );
            Thread.sleep(90L);
            daemon.store().recordTerminalNotice("test", "claude-code", CLAUDE_SESSION, "c".repeat(48), "claude_mcp_meta_key_0001", "srv-1", "COMPLETED", 0);
            CliOutput woken = waiterFuture.get(5, TimeUnit.SECONDS);
            assertThat(woken.exitCode()).isEqualTo(2);
            assertThat(woken.stderr()).contains("[Opermand completion notice]", "c".repeat(48));

            // While ResidentDaemon is running, SessionStart must NOT spawn a duplicate daemon
            List<List<String>> spawnedWhenRunning = new java.util.ArrayList<>();
            CommandRunner spyRunner = new CommandRunner() {
                @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(List<String> command, Path workDir) {
                    spawnedWhenRunning.add(List.copyOf(command));
                    return 9001L;
                }
            };
            Path fakeJar = dir.resolve("opermand-client.jar");
            Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
            env.getPropertySources().addFirst(new MapPropertySource("jarProp", Map.of("OPERMAND_CLIENT_JAR", fakeJar.toString())));
            CliOutput sessionStartRunning = runCli(
                new String[]{"--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchConfigFile.toString(), "--host", "antigravity", "--event", "SessionStart"},
                "{\"conversationId\":\"" + AGY_SESSION + "\",\"hookEventName\":\"SessionStart\"}",
                env,
                spyRunner
            );
            assertThat(sessionStartRunning.exitCode()).isZero();
            assertThat(spawnedWhenRunning).isEmpty();
        }

        // Once ResidentDaemon is stopped, SessionStart silently auto-starts the background daemon
        List<List<String>> spawnedWhenStopped = new java.util.ArrayList<>();
        CommandRunner spyStoppedRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) {
                spawnedWhenStopped.add(List.copyOf(command));
                return 9002L;
            }
        };
        Path fakeJar2 = dir.resolve("opermand-client-2.jar");
        Files.writeString(fakeJar2, "jar", StandardCharsets.UTF_8);
        StandardEnvironment stoppedEnv = new StandardEnvironment();
        stoppedEnv.getPropertySources().addFirst(new MapPropertySource("stoppedTest", Map.of(
            "OPERMAND_STATE_DIR", stateDir.toString(),
            "OPERMAND_CLIENT_JAR", fakeJar2.toString()
        )));
        CliOutput sessionStartStopped = runCli(
            new String[]{"--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchConfigFile.toString(), "--host", "antigravity", "--event", "SessionStart"},
            "{\"conversationId\":\"" + AGY_SESSION + "\",\"hookEventName\":\"SessionStart\"}",
            stoppedEnv,
            spyStoppedRunner
        );
        assertThat(sessionStartStopped.exitCode()).isZero();
        assertThat(spawnedWhenStopped).hasSize(1);
        assertThat(spawnedWhenStopped.getFirst()).contains("daemon", "--watch-config", watchConfigFile.toString());
    }

    @Test
    @DisplayName("Antigravity sidecar relay wakes immediately via long-poll claim_wake and releases lease on error/transient failure without 30s stall")
    void sidecarLongPollInstantWakeAndCrashLeaseRelease(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state-fast");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path fakeAgentApi = dir.resolve("language_server.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);

        Clock clock = Clock.systemUTC();
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, clock);
        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(), null);
        OperationObserver noopObserver = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        StandardEnvironment agyEnv = envOf(Map.of(
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-secret"
        ));

        AtomicInteger sendCalls = new AtomicInteger();
        CommandRunner flakyThenOkRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                int call = sendCalls.incrementAndGet();
                if (call == 1) {
                    throw new LinkageError("Simulated overwritten JAR classload error");
                }
                if (call == 2) {
                    return new CommandResult(1, "", "transient server restart");
                }
                return new CommandResult(0, "ok", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workDir) {
                return 0L;
            }
        };
        CompletionWaker waker = new CompletionWaker(agyEnv, JSON, flakyThenOkRunner);
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-fast-wake-");

        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, noopObserver, waker, inbox, agyEnv, clock, fs, exec, JSON
        ).orElseThrow()) {
            DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, JSON, fs);
            AntigravitySidecarRelay relay = new AntigravitySidecarRelay(ipcClient, waker, null);

            // 1. Long-polling claimNextWake wakes immediately (< 500ms) even with 15s waitMs
            long t0 = System.nanoTime();
            java.util.concurrent.CompletableFuture<java.util.Optional<DaemonStateStore.NoticeEntry>> claimFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> daemon.store().claimNextWake("antigravity", 8_000L, 15_000L));
            Thread.sleep(60L);
            DaemonStateStore.RecordOutcome rec1 = daemon.store().recordTerminalNotice(
                "test", "antigravity", AGY_SESSION, "d".repeat(48), "fast_wake_key_0001", "default", "COMPLETED", 0
            );
            java.util.Optional<DaemonStateStore.NoticeEntry> fastClaimed = claimFuture.get(2, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(fastClaimed).isPresent();
            assertThat(elapsedMs).isLessThan(1_500L);
            daemon.store().releaseWakeLease(rec1.notice().receipt(), 0L, "TEST_RESET");

            // 2. Relay attempt #1 throws LinkageError -> releases lease (500ms), attempt #2 gets exitCode=1 -> retries (1500ms), attempt #3 succeeds!
            org.assertj.core.api.Assertions.assertThatThrownBy(relay::pollOnce).isInstanceOf(LinkageError.class);
            Thread.sleep(550L);
            assertThat(relay.pollOnce()).isTrue(); // attempt #2: transient exitCode=1 -> schedules 1.5s retry
            Thread.sleep(1_550L);
            assertThat(relay.pollOnce()).isTrue(); // attempt #3: exitCode=0 -> REQUESTED!
            assertThat(sendCalls.get()).isEqualTo(3);

            JsonNode lastWake = JSON.readTree(Files.readString(stateDir.resolve("watchers").resolve("last-wake.json"), StandardCharsets.UTF_8));
            assertThat(lastWake.path("state").asString()).isEqualTo("requested");

            // 3. Authenticated daemon --stop triggers shutdown cleanly
            CliOutput stopOut = runCli(
                new String[]{"daemon", "--stop", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
                "", agyEnv, flakyThenOkRunner
            );
            assertThat(stopOut.exitCode()).isZero();
            assertThat(JSON.readTree(stopOut.stdout()).path("stopped").asBoolean()).isTrue();
        }
    }

    private record CliOutput(int exitCode, String stdout, String stderr) {
    }

    private CliOutput runCli(String[] args, String stdin, StandardEnvironment env, CommandRunner runner) {
        return runCliWithSlice(args, stdin, env, runner, ClientCommand.DEFAULT_DAEMON_WAIT_SLICE_MS);
    }

    private CliOutput runCliWithSlice(String[] args, String stdin, StandardEnvironment env, CommandRunner runner, long sliceMs) {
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
            Clock.systemUTC(),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
            unusedUpload,
            unusedObserver,
            new Sha256Digester(),
            runner,
            Thread::sleep,
            sliceMs
        );
        int code = cmd.run(args);
        return new CliOutput(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }
}
