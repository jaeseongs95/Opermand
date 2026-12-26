package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.cli.ClientCommand;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.client.watch.BatchWatchItemStatus;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.OperationWatcher;
import io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0460")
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
                  "servers": ["primary_mcp"],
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
                        BatchWatchItemStatus.CHANGED,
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
                    "ServerName": "primary_mcp",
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
            awaitCondition(() -> !daemon.store().listPending("antigravity", AGY_SESSION, 0L).isEmpty());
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0461")
    @Test
    @DisplayName("ResidentDaemon enforces static-trust IPC rejection, falls back to legacy v4.2.2 observe, dispatches Codex --resume, and prevents Claude --wait loops")
    void staticTrustRejectionLegacyFallbackCodexWakeAndClaudeWaitCursor(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state2");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path tokenFile = dir.resolve("test.tok");
        Files.writeString(tokenFile, "test-tok-secret\n", StandardCharsets.UTF_8);

        Path binDir = dir.resolve("bin");
        Files.createDirectories(binDir);
        Path codexBin = binDir.resolve("codex");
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0462")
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

        OperationWatcher watcher = new OperationWatcher(
            observer,
            mutableClock,
            _ -> now[0] = now[0].plusMillis(5_000L),
            () -> TimeUnit.MILLISECONDS.toNanos(now[0].toEpochMilli())
        );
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0463")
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
            try (java.util.concurrent.ExecutorService waitExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<CliOutput> waiterFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    runCliWithSlice(
                        new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "1500",
                            "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString()},
                        "", env, noopRunner, 25L
                    ), waitExec
                );
                awaitCondition(() -> !waiterFuture.isDone(), 1_000L);
                daemon.store().recordTerminalNotice("test", "claude-code", CLAUDE_SESSION, "c".repeat(48), "claude_mcp_meta_key_0001", "srv-1", "COMPLETED", 0);
                CliOutput woken = waiterFuture.get(5, TimeUnit.SECONDS);
                assertThat(woken.exitCode()).isEqualTo(2);
                assertThat(woken.stderr()).contains("[Opermand completion notice]", "c".repeat(48));
            }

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
        StandardEnvironment stoppedEnv = envOf(Map.of(
            "OPERMAND_STATE_DIR", stateDir.toString(),
            "OPERMAND_CLIENT_JAR", fakeJar2.toString()
        ));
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0464")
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
            DaemonStateStore.RecordOutcome rec1;
            java.util.Optional<DaemonStateStore.NoticeEntry> fastClaimed;
            try (java.util.concurrent.ExecutorService claimExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<java.util.Optional<DaemonStateStore.NoticeEntry>> claimFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> daemon.store().claimNextWake("antigravity", 8_000L, 15_000L), claimExec);
                awaitCondition(() -> !claimFuture.isDone(), 1_000L);
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(40L));
                rec1 = daemon.store().recordTerminalNotice(
                    "test", "antigravity", AGY_SESSION, "d".repeat(48), "fast_wake_key_0001", "default", "COMPLETED", 0
                );
                fastClaimed = claimFuture.get(2, TimeUnit.SECONDS);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(fastClaimed).isPresent();
            assertThat(elapsedMs).isLessThan(1_500L);
            daemon.store().releaseWakeLease(rec1.notice().receipt(), 0L, "TEST_RESET");

            // 2. Relay attempt #1 throws LinkageError -> releases lease (500ms), attempt #2 gets exitCode=1 -> retries (1500ms), attempt #3 succeeds!
            org.assertj.core.api.Assertions.assertThatThrownBy(relay::pollOnce).isInstanceOf(LinkageError.class);
            awaitCondition(relay::pollOnce, 2_000L); // attempt #2: transient exitCode=1 -> schedules 1.5s retry
            awaitCondition(relay::pollOnce, 3_000L); // attempt #3: exitCode=0 -> REQUESTED!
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

        // 4. Stopping when no daemon is running reports stopped=false cleanly, and relay rejects non-antigravity host
        CliOutput stopWhenDown = runCli(
            new String[]{"daemon", "--stop", "--state-dir", stateDir.resolve("never-started").toString(), "--inbox", inboxFile.toString()},
            "", agyEnv, flakyThenOkRunner
        );
        assertThat(stopWhenDown.exitCode()).isZero();
        assertThat(JSON.readTree(stopWhenDown.stdout()).path("stopped").asBoolean()).isFalse();

        CliOutput badRelayHost = runCli(
            new String[]{"relay", "--host", "codex", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
            "", agyEnv, flakyThenOkRunner
        );
        assertThat(badRelayHost.exitCode()).isEqualTo(1);
        assertThat(badRelayHost.stderr()).contains("antigravity");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0465")
    @Test
    @DisplayName("Relay runUntilStopped, lease exhaustion, route tokenEnv/fallback boundaries, string mcp_server, and daemon CLI lifecycle")
    void relayLoopLeaseExhaustionRouteTokensAndDaemonCliBoundaries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state-bounds");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path fakeAgentApi = dir.resolve("language_server.exe");
        Files.writeString(fakeAgentApi, "bin", StandardCharsets.UTF_8);

        Path extraTok = dir.resolve("both-tok.tok");
        Files.writeString(extraTok, "both-tok-secret\n", StandardCharsets.UTF_8);
        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("env-route", "https://env.opermand.test", null, "OPERMAND_STAGING_ROUTE_TOKEN", null, List.of("ssh-env-mcp"), List.of()),
            new WatchRouteConfig.Route("hints-route", "https://hints.opermand.test", null, "OPERMAND_STAGING_ROUTE_TOKEN", null, List.of("opermand-srv", "portal_srv", "opermand_srv"), List.of()),
            new WatchRouteConfig.Route("both-route", "https://both.opermand.test", extraTok.toString(), "OPERMAND_STAGING_ROUTE_TOKEN", null, List.of("ssh-both-mcp"), List.of()),
            new WatchRouteConfig.Route("missing-env-route", "https://missing-env.opermand.test", "   ", "OPERMAND_TEST_ROUTE_TOKEN", null, List.of("ssh-missing-mcp"), List.of()),
            new WatchRouteConfig.Route("global-fallback-route", "https://global.opermand.test", null, "   ", null, List.of("ssh-global-mcp"), List.of())
        ), null);

        // Normalized mcpServerName match ("ssh_env_mcp" -> "ssh-env-mcp"), structured delimiters, and rejection of ambiguous single-'_' prefix
        assertThat(routeConfig.matchTool("submit", "ssh_env_mcp", null))
            .isPresent()
            .get()
            .extracting(WatchRouteConfig.Route::name)
            .isEqualTo("env-route");
        assertThat(routeConfig.matchTool("mcp__ssh_env_mcp__submit", null, null))
            .isPresent()
            .get()
            .extracting(WatchRouteConfig.Route::name)
            .isEqualTo("env-route");
        assertThat(routeConfig.matchTool("ssh_env_mcp_submit", null, null)).isEmpty();
        assertThat(routeConfig.matchTool("mcp:ssh_env_mcp:submit", null, null))
            .isPresent()
            .get()
            .extracting(WatchRouteConfig.Route::name)
            .isEqualTo("env-route");
        assertThat(routeConfig.matchTool("submit", "completely_unknown_mcp", null)).isEmpty();

        List<String> observedAuthHeaders = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        OperationObserver authRecordingObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                observedAuthHeaders.add(origin.getHost() + "|" + authHeader);
                return new ObservedOperation(id, null, "default", "COMPLETED", false, null, 0, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                observedAuthHeaders.add(origin.getHost() + "|" + authHeader);
                String deterministicId = String.format("%048x", Integer.toUnsignedLong(key.hashCode()) + 1L);
                return new ObservedOperation(deterministicId, key, "default", "COMPLETED", false, null, 0, false);
            }
        };

        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_STAGING_ROUTE_TOKEN", "named-env-secret",
            "OPERMAND_DEVICE_TOKEN", "global-fallback-secret",
            "ANTIGRAVITY_AGENTAPI_EXE", fakeAgentApi.toString(),
            "ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234",
            "ANTIGRAVITY_CSRF_TOKEN", "csrf-secret"
        ));

        CommandRunner alwaysNonZeroRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(2, "", "permanent error"); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        Clock clock = Clock.systemUTC();
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(inboxFile, JSON, clock);
        CompletionWaker waker = new CompletionWaker(env, JSON, alwaysNonZeroRunner);

        // Disconnected relay runUntilStopped backs off and exits cleanly when stopLatch counts down
        DaemonIpcClient disconnectedClient = new DaemonIpcClient(dir.resolve("offline-state"), JSON, fs);
        AntigravitySidecarRelay offlineRelay = new AntigravitySidecarRelay(disconnectedClient, waker, null);
        assertThat(offlineRelay.pollOnce()).isFalse();
        java.util.concurrent.CountDownLatch offlineStop = new java.util.concurrent.CountDownLatch(1);
        try (java.util.concurrent.ExecutorService loopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.CompletableFuture<Void> offlineLoop =
                java.util.concurrent.CompletableFuture.runAsync(() -> offlineRelay.runUntilStopped(offlineStop, 120L), loopExec);
            offlineStop.countDown();
            offlineLoop.get(3, TimeUnit.SECONDS);
        }

        Path watchCfg = dir.resolve("bounds-watch.json");
        Files.writeString(watchCfg, """
            {
              "routes": [
                {
                  "name": "env-route",
                  "origin": "https://env.opermand.test",
                  "tokenEnv": "OPERMAND_STAGING_ROUTE_TOKEN",
                  "servers": ["ssh-env-mcp"],
                  "tools": []
                },
                {
                  "name": "hints-route",
                  "origin": "https://hints.opermand.test",
                  "tokenEnv": "OPERMAND_STAGING_ROUTE_TOKEN",
                  "servers": ["opermand-srv", "portal_srv", "opermand_srv"],
                  "tools": []
                }
              ]
            }
            """, StandardCharsets.UTF_8);

        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-bounds-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, authRecordingObserver, waker, inbox, env, clock, fs, exec, JSON
        ).orElseThrow()) {
            // CLI daemon subcommand detects alreadyRunning=true when singleton lock is held
            CliOutput alreadyRunningOut = runCli(
                new String[]{"daemon", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                "", env, alwaysNonZeroRunner
            );
            assertThat(alreadyRunningOut.exitCode()).isZero();
            assertThat(JSON.readTree(alreadyRunningOut.stdout()).path("alreadyRunning").asBoolean()).isTrue();

            // String-form mcp_server metadata in Claude PostToolUse registers watch on env-route
            String stringMetaStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__alias__submit",
                  "mcp_server": "ssh-env-mcp",
                  "tool_input": { "operationKey": "string_mcp_server_key_01", "target": "default" }
                }
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                stringMetaStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();

            // Verify tokenEnv route uses OPERMAND_STAGING_ROUTE_TOKEN, missing tokenEnv route blocks global fallback, and route without explicit source uses OPERMAND_DEVICE_TOKEN
            daemon.store().registerWatch("both-route", "codex", CODEX_SESSION, "7".repeat(48), null, "default");
            daemon.store().registerWatch("missing-env-route", "codex", CODEX_SESSION, "a".repeat(48), null, "default");
            daemon.store().registerWatch("global-fallback-route", "antigravity", AGY_SESSION, "b".repeat(48), null, "default");
            daemon.pollOnce(20L);
            assertThat(observedAuthHeaders).contains(
                "env.opermand.test|Bearer named-env-secret",
                "global.opermand.test|Bearer global-fallback-secret"
            );
            assertThat(observedAuthHeaders.stream().anyMatch(s -> s.startsWith("missing-env.opermand.test|"))).isFalse();

            // Connected relay runUntilStopped processes leased wake attempts, exhausts MAX_WAKE_ATTEMPTS=4 -> FAILED, and timeouts cleanly
            DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, JSON, fs);
            AntigravitySidecarRelay connectedRelay = new AntigravitySidecarRelay(ipcClient, waker, null);
            assertThat(daemon.store().claimNextWake("antigravity", 1_000L, 40L)).isPresent(); // attempt 1
            String agyReceipt = daemon.store().listPending("antigravity", AGY_SESSION, 0L).getFirst().receipt();
            daemon.store().releaseWakeLease(agyReceipt, 0L, "RETRY_1");
            assertThat(connectedRelay.pollOnce()).isTrue(); // attempt 2 -> releaseWakeLease(1500ms)
            daemon.store().releaseWakeLease(agyReceipt, 0L, "FAST_FORWARD_2");
            assertThat(connectedRelay.pollOnce()).isTrue(); // attempt 3 -> releaseWakeLease(1500ms)
            daemon.store().releaseWakeLease(agyReceipt, 0L, "FAST_FORWARD_3");
            assertThat(connectedRelay.pollOnce()).isTrue(); // attempt 4 == MAX_TRANSIENT_WAKE_ATTEMPTS -> reports FAILED!
            assertThat(daemon.store().releaseWakeLease(agyReceipt, 0L, "NOT_DISPATCHING")).isEmpty();
            assertThat(daemon.store().claimNextWake("antigravity", 1_000L, 30L)).isEmpty(); // wait timeout returns empty

            // Run connected relay loop briefly and stop cleanly
            java.util.concurrent.CountDownLatch connectedStop = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService loopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> connectedLoop =
                    java.util.concurrent.CompletableFuture.runAsync(() -> connectedRelay.runUntilStopped(connectedStop, 100L), loopExec);
                awaitCondition(() -> !connectedLoop.isDone(), 1_000L);
                connectedStop.countDown();
                connectedLoop.get(3, TimeUnit.SECONDS);
            }

            // Direct store releaseWakeLease exhaustion at MAX_WAKE_ATTEMPTS=4, interrupted claimNextWake, and UNAVAILABLE report_wake
            DaemonStateStore.RecordOutcome rec2 = daemon.store().recordTerminalNotice(
                "env-route", "antigravity", AGY_SESSION, "f".repeat(48), "exhaust_lease_key_02", "default", "COMPLETED", 0
            );
            String r2 = rec2.notice().receipt();
            for (int i = 0; i < 4; i++) {
                assertThat(daemon.store().claimNextWake("antigravity", 1_000L, 20L)).isPresent();
                if (i < 3) {
                    assertThat(daemon.store().releaseWakeLease(r2, 0L, "RETRY_" + i)).isPresent();
                }
            }
            // Attempt count is now 4 == MAX_WAKE_ATTEMPTS: releaseWakeLease transitions directly to FAILED
            assertThat(daemon.store().releaseWakeLease(r2, 100L, "MAX_ATTEMPTS_EXHAUSTED"))
                .isPresent()
                .get()
                .extracting(DaemonStateStore.NoticeEntry::wakeState)
                .isEqualTo("FAILED");

            // Report UNAVAILABLE via IPC and verify last-wake.json records state="unavailable" without reasonCode when null
            ipcClient.send("report_wake", Map.of("receipt", r2, "wakeState", "UNAVAILABLE"));
            JsonNode unavailWake = JSON.readTree(Files.readString(stateDir.resolve("watchers").resolve("last-wake.json"), StandardCharsets.UTF_8));
            assertThat(unavailWake.path("state").asString()).isEqualTo("unavailable");
            assertThat(unavailWake.has("reasonCode")).isFalse();

            // Non-antigravity claim_wake over IPC and waitMs=0 daemon wait_next (string_mcp_server_key_01 is pending -> deterministic exitCode=2)
            assertThat(ipcClient.send("claim_wake", Map.of("host", "codex", "leaseMs", 1_000L))).isPresent();
            CliOutput zeroWait = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "0",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
                "", env, alwaysNonZeroRunner
            );
            assertThat(zeroWait.exitCode()).isEqualTo(2);
            assertThat(zeroWait.stderr()).contains("string_mcp_server_key_01");

            // Interrupted claimNextWake restores interrupt status and returns empty
            java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
            Thread intThread = new Thread(() -> {
                Thread.currentThread().interrupt();
                Optional<DaemonStateStore.NoticeEntry> res = daemon.store().claimNextWake("antigravity", 1_000L, 500L);
                wasInterrupted.set(Thread.currentThread().isInterrupted() && res.isEmpty());
            });
            intThread.start();
            intThread.join(2_000L);
            assertThat(wasInterrupted.get()).isTrue();

            // Blank object/string mcp_server falls back cleanly to server_name, portal/opermand servers match hints-route,
            // while non-opermand and unconfigured servers are NOT registered in activeWatches()
            String blankMetaStdin = """
                {"session_id":"%s","hook_event_name":"PostToolUse","tool_name":"mcp__custom__submit","mcp_server":{"name":""},"server_name":"opermand-srv","tool_input":{"operationKey":"blank_meta_opermand_hint_01"}}
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                blankMetaStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            String blankStrMetaStdin = """
                {"session_id":"%s","hook_event_name":"PostToolUse","tool_name":"mcp__custom__submit","mcp_server":"","server_name":"opermand-srv","tool_input":{"operationKey":"blank_str_opermand_hint_02"}}
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                blankStrMetaStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            String portalToolStdin = """
                {"session_id":"%s","hook_event_name":"PostToolUse","tool_name":"mcp__portal_srv__submit","tool_input":{"operationKey":"portal_tool_name_hint_003"}}
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                portalToolStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            String opermandToolStdin = """
                {"session_id":"%s","hook_event_name":"PostToolUse","tool_name":"mcp__opermand_srv__submit","tool_input":{"operationKey":"opermand_tool_name_hint_04"}}
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                opermandToolStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            String nonOpermandStdin = """
                {"session_id":"%s","hook_event_name":"PostToolUse","tool_name":"mcp__github__list_prs","mcp_server":"github","tool_input":{"operationKey":"github_must_not_register_05"}}
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                nonOpermandStdin, env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            daemon.pollOnce(20L);
            List<String> registeredOrCompletedHints = java.util.stream.Stream.concat(
                daemon.store().activeWatches().stream()
                    .filter(w -> "hints-route".equals(w.routeName()))
                    .map(DaemonStateStore.WatchEntry::operationKey),
                daemon.store().listPending("claude-code", CLAUDE_SESSION, 0L).stream()
                    .filter(n -> "hints-route".equals(n.routeName()))
                    .map(DaemonStateStore.NoticeEntry::operationKey)
            ).distinct().toList();
            assertThat(registeredOrCompletedHints)
                .containsExactlyInAnyOrder(
                    "blank_meta_opermand_hint_01",
                    "blank_str_opermand_hint_02",
                    "portal_tool_name_hint_003",
                    "opermand_tool_name_hint_04"
                );
            assertThat(daemon.store().activeWatches())
                .extracting(DaemonStateStore.WatchEntry::operationKey)
                .doesNotContain("github_must_not_register_05");
            assertThat(daemon.store().listPending("claude-code", CLAUDE_SESSION, 0L))
                .extracting(DaemonStateStore.NoticeEntry::operationKey)
                .doesNotContain("github_must_not_register_05");

            // SessionStart with --wait picks up the newly completed hints-route notices (exitCode=2), and a second call sees no newer notices (exitCode=0)
            Path emptyRoutesCfg = dir.resolve("empty-routes.json");
            Files.writeString(emptyRoutesCfg, "{\"routes\":[]}", StandardCharsets.UTF_8);
            CliOutput sessionStartWait1 = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "10",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                "{\"session_id\":\"" + CLAUDE_SESSION + "\",\"hook_event_name\":\"SessionStart\"}",
                env, alwaysNonZeroRunner
            );
            assertThat(sessionStartWait1.exitCode()).isEqualTo(2);
            assertThat(sessionStartWait1.stderr()).contains("blank_meta_opermand_hint_01");
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "10",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                "{\"session_id\":\"" + CLAUDE_SESSION + "\",\"hook_event_name\":\"SessionStart\"}",
                env, alwaysNonZeroRunner
            ).exitCode()).isZero();
            assertThat(runCli(
                new String[]{"--host", "antigravity", "--event", "SessionStart",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", emptyRoutesCfg.toString()},
                "{\"conversationId\":\"" + AGY_SESSION + "\",\"hookEventName\":\"SessionStart\"}",
                env, alwaysNonZeroRunner
            ).exitCode()).isZero();

            // releaseWakeLease on unknown and acked receipts returns empty, and blank wakeReason is omitted from last-wake.json
            assertThat(daemon.store().releaseWakeLease("00000000-0000-4000-8000-000000000000", 0L, "MISSING")).isEmpty();
            DaemonStateStore.RecordOutcome recAcked = daemon.store().recordTerminalNotice(
                "env-route", "antigravity", AGY_SESSION, "8".repeat(48), "acked_skip_wake_key_04", "default", "COMPLETED", 0
            );
            daemon.store().ack("antigravity", AGY_SESSION, recAcked.notice().receipt(), recAcked.notice().claim());
            assertThat(daemon.store().releaseWakeLease(recAcked.notice().receipt(), 0L, "ACKED")).isEmpty();
            ipcClient.send("report_wake", Map.of("receipt", recAcked.notice().receipt(), "wakeState", "REQUESTED", "reason", "   "));
            JsonNode blankReasonWake = JSON.readTree(Files.readString(stateDir.resolve("watchers").resolve("last-wake.json"), StandardCharsets.UTF_8));
            assertThat(blankReasonWake.path("state").asString()).isEqualTo("requested");
            assertThat(blankReasonWake.has("reasonCode")).isFalse();

            // awaitShutdown unblocks via external stopLatch first, then via IPC shutdown
            java.util.concurrent.CountDownLatch externalStopFirst = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService stopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> extFut =
                    java.util.concurrent.CompletableFuture.runAsync(() -> daemon.awaitShutdown(externalStopFirst), stopExec);
                awaitCondition(() -> !extFut.isDone(), 1_000L);
                externalStopFirst.countDown();
                extFut.get(3, TimeUnit.SECONDS);
            }

            // Wait across an active 1s lease so claimNextWake computes untilMs and reclaims upon expiry
            DaemonStateStore.RecordOutcome rec3 = daemon.store().recordTerminalNotice(
                "env-route", "antigravity", AGY_SESSION, "9".repeat(48), "reclaim_lease_key_03", "default", "COMPLETED", 0
            );
            assertThat(daemon.store().claimNextWake("antigravity", 1_000L, 0L)).isPresent();
            assertThat(daemon.store().claimNextWake("antigravity", 1_000L, 1_300L)).isPresent();
            assertThat(daemon.store().reportWakeResult(rec3.notice().receipt(), "FAILED", "TEST_FAILED_STATE")).isPresent();
            ipcClient.send("report_wake", Map.of("receipt", rec3.notice().receipt(), "wakeState", "FAILED", "reason", "TEST_FAILED_STATE"));
            JsonNode failedWake = JSON.readTree(Files.readString(stateDir.resolve("watchers").resolve("last-wake.json"), StandardCharsets.UTF_8));
            assertThat(failedWake.path("state").asString()).isEqualTo("unknown");
            assertThat(failedWake.path("reasonCode").asString()).isEqualTo("TEST_FAILED_STATE");

            // awaitShutdown unblocks cleanly when shutdown IPC is received
            java.util.concurrent.CountDownLatch externalStop = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService stopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> awaitFut =
                    java.util.concurrent.CompletableFuture.runAsync(() -> daemon.awaitShutdown(externalStop), stopExec);
                awaitCondition(() -> !awaitFut.isDone(), 1_000L);
                ipcClient.send("shutdown", Map.of());
                awaitFut.get(3, TimeUnit.SECONDS);
            }
        }

        // SessionStart when daemon is offline and spawnDetached throws emits DAEMON_AUTOSTART_FAILED without aborting hook
        Path fakeJar3 = dir.resolve("autostart-fail.jar");
        Files.writeString(fakeJar3, "jar", StandardCharsets.UTF_8);
        StandardEnvironment failSpawnEnv = envOf(Map.of(
            "OPERMAND_STAGING_ROUTE_TOKEN", "named-env-secret",
            "OPERMAND_CLIENT_JAR", fakeJar3.toString()
        ));
        CommandRunner throwingSpawnRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) {
                throw new IllegalStateException("Simulated spawn failure");
            }
        };
        CliOutput badAutoStart = runCli(
            new String[]{"--host", "antigravity", "--event", "SessionStart", "--state-dir", dir.resolve("autostart-fail-state").toString(),
                "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
            "{\"conversationId\":\"" + AGY_SESSION + "\",\"hookEventName\":\"SessionStart\"}",
            failSpawnEnv, throwingSpawnRunner
        );
        assertThat(badAutoStart.exitCode()).isZero();
        assertThat(badAutoStart.stderr()).contains("DAEMON_AUTOSTART_FAILED");

        // Relay default pollIntervalMs=0 and INVALID_WAKE_UUID / suppressed release_wake error handling via custom DaemonIpcServer
        Path customIpcDir = dir.resolve("custom-ipc");
        SimpleAsyncTaskExecutor customExec = new SimpleAsyncTaskExecutor("custom-ipc-");
        java.util.concurrent.atomic.AtomicInteger customClaims = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> reportedReason = new java.util.concurrent.atomic.AtomicReference<>();
        try (DaemonIpcServer customSrv = new DaemonIpcServer(customIpcDir, JSON, fs, customExec, req -> {
            String cmd = req.path("command").asString("");
            if ("claim_wake".equals(cmd)) {
                int c = customClaims.incrementAndGet();
                if (c == 1) {
                    return Map.of("ok", true, "hasNotice", true, "sessionId", "not-a-uuid", "receipt", "bad", "wakeAttempts", 1);
                }
                if (c == 2) {
                    return Map.of("ok", true, "hasNotice", true, "sessionId", AGY_SESSION, "receipt", AGY_SESSION, "wakeAttempts", 1);
                }
                return Map.of("ok", true, "hasNotice", false);
            }
            if ("report_wake".equals(cmd)) {
                reportedReason.set(req.path("reason").asString(""));
                return Map.of("ok", true);
            }
            return Map.of("ok", true);
        })) {
            java.util.Objects.requireNonNull(customSrv);
            AntigravitySidecarRelay customRelay = createCorruptingRelay(customIpcDir, env, fs);
            assertThat(customRelay.pollOnce()).isTrue();
            assertThat(reportedReason.get()).isEqualTo("INVALID_WAKE_UUID");

            // Corrupt daemon.endpoint mid-wake -> DaemonIpcClient handles JacksonException cleanly without leaking it while LinkageError propagates
            org.assertj.core.api.Assertions.assertThatThrownBy(customRelay::pollOnce)
                .isInstanceOf(LinkageError.class)
                .hasMessageContaining("Primary wake error");
        }

        // Custom IPC server returning ok=false exercises negative IPC branches and default relay host/pollIntervalMs=0 interruption
        Path negIpcDir = dir.resolve("neg-ipc");
        SimpleAsyncTaskExecutor negExec = new SimpleAsyncTaskExecutor("neg-ipc-");
        try (DaemonIpcServer negSrv = new DaemonIpcServer(negIpcDir, JSON, fs, negExec, _ -> Map.of("ok", false))) {
            java.util.Objects.requireNonNull(negSrv);
            assertThat(runCli(
                new String[]{"daemon", "--stop", "--state-dir", negIpcDir.toString(), "--inbox", inboxFile.toString()},
                "", failSpawnEnv, throwingSpawnRunner
            ).stdout()).contains("\"stopped\":false");
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--session", "neg-ipc-empty-sess", "--wait", "--wait-timeout-ms", "15",
                    "--state-dir", negIpcDir.toString(), "--inbox", inboxFile.toString()},
                "", failSpawnEnv, throwingSpawnRunner
            ).exitCode()).isZero();
            assertThat(runCli(
                new String[]{"--host", "antigravity", "--event", "SessionStart",
                    "--state-dir", negIpcDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                "{\"conversationId\":\"" + AGY_SESSION + "\",\"hookEventName\":\"SessionStart\"}",
                failSpawnEnv, throwingSpawnRunner
            ).stderr()).contains("DAEMON_AUTOSTART_FAILED");
        }

        // Default relay host ("antigravity"), explicit --poll-wait-ms, and pollIntervalMs=0 exit cleanly on interrupt/stop
        java.util.concurrent.CountDownLatch zeroPollStop = new java.util.concurrent.CountDownLatch(1);
        try (java.util.concurrent.ExecutorService loopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.CompletableFuture<Void> zeroPollLoop =
                java.util.concurrent.CompletableFuture.runAsync(() -> offlineRelay.runUntilStopped(zeroPollStop, 0L), loopExec);
            zeroPollStop.countDown();
            zeroPollLoop.get(3, TimeUnit.SECONDS);
        }

        Thread relayThread = new Thread(() -> runCli(
            new String[]{"relay", "--poll-wait-ms", "120", "--state-dir", dir.resolve("offline-relay-default").toString(), "--inbox", inboxFile.toString()},
            "", env, alwaysNonZeroRunner
        ));
        relayThread.start();
        awaitCondition(relayThread::isAlive, 1_000L);
        relayThread.interrupt();
        relayThread.join(3_000L);
        Thread relayThreadDefaultPoll = new Thread(() -> runCli(
            new String[]{"relay", "--state-dir", dir.resolve("offline-relay-default-poll").toString(), "--inbox", inboxFile.toString()},
            "", env, alwaysNonZeroRunner
        ));
        relayThreadDefaultPoll.start();
        awaitCondition(relayThreadDefaultPoll::isAlive, 1_000L);
        relayThreadDefaultPoll.interrupt();
        relayThreadDefaultPoll.join(3_000L);
        assertThat(relayThreadDefaultPoll.isAlive()).isFalse();

        // Offline --wait fallback uses inbox.waitForPending when daemon is down
        CliOutput offlineWait = runCli(
            new String[]{"--host", "claude-code", "--session", "offline-sess-01", "--wait", "--wait-timeout-ms", "30",
                "--state-dir", dir.resolve("offline-state").toString(), "--inbox", inboxFile.toString()},
            "", env, alwaysNonZeroRunner
        );
        assertThat(offlineWait.exitCode()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0466")
    @Test
    @DisplayName("ResidentDaemon polls all active watches beyond 64 without starving watch #65+ when the first 64 stay pending")
    void pollRouteDoesNotStarveWatchesBeyondSixtyFour(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("starvation-state");
        Path tokenFile = dir.resolve("route.tok");
        Files.writeString(tokenFile, "starvation-token-01\n", StandardCharsets.UTF_8);
        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", tokenFile.toString(), null, null, List.of("prod_mcp"), List.of())
        ), null);

        List<String> allIds = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            allIds.add(String.format("%048x", i + 1));
        }
        String watch65Id = allIds.get(64);
        String watch70Id = allIds.get(69);
        java.util.Set<String> observedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.AtomicInteger batchCalls = new java.util.concurrent.atomic.AtomicInteger();
        OperationObserver chunkObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs) {
                throw new AssertionError("Should use watchBatch");
            }

            @Override
            public ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs) {
                throw new AssertionError("Should use watchBatch");
            }

            @Override
            public BatchWatchResult watchBatch(URI adminOrigin, String authorizationHeader, List<BatchWatchTarget> targets, long waitMs) {
                batchCalls.incrementAndGet();
                assertThat(targets.size()).isLessThanOrEqualTo(64);
                List<BatchWatchItemResult> items = new ArrayList<>(targets.size());
                for (BatchWatchTarget target : targets) {
                    observedIds.add(target.id());
                    if (watch65Id.equals(target.id()) || watch70Id.equals(target.id())) {
                        items.add(new BatchWatchItemResult(
                            target.id(), null, BatchWatchItemStatus.CHANGED, 2L,
                            new ObservedOperation(target.id(), null, "srv-1", "COMPLETED", false, null, 0, false)
                        ));
                    } else {
                        items.add(new BatchWatchItemResult(target.id(), null, BatchWatchItemStatus.UNCHANGED, 1L, null));
                    }
                }
                return new BatchWatchResult(true, items, false);
            }
        };

        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 1L; }
        };
        StandardEnvironment env = envOf(Map.of());
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("starve-test-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, chunkObserver,
            new CompletionWaker(env, JSON, noopRunner),
            null, env, Clock.systemUTC(), new SafeFilesystem(), exec, JSON
        ).orElseThrow()) {
            for (int i = 0; i < 70; i++) {
                daemon.store().registerWatch("prod", "antigravity", "sess-starve", allIds.get(i), null, "srv-1");
            }
            daemon.pollOnce(50L);
            assertThat(batchCalls.get()).isGreaterThanOrEqualTo(2);
            assertThat(observedIds).containsAll(allIds);

            List<DaemonStateStore.NoticeEntry> notices = daemon.store().listPending("antigravity", "sess-starve", 0L);
            assertThat(notices).extracting(DaemonStateStore.NoticeEntry::requestId)
                .containsExactlyInAnyOrder(watch65Id, watch70Id);
            assertThat(daemon.store().activeWatches()).hasSize(68);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0467")
    @Test
    @DisplayName("ResidentDaemon covers legacy observe fallback, non-retryable abandonment, IPC command validation, expired watch pruning, and Codex wake state mappings")
    void daemonLegacyFallbackIpcGuardsAndWakeMappings(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("daemon-boundaries");
        WatchRouteConfig routeConfig = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("global-fallback", "https://legacy.example.test", null, null, null, List.of("legacy_mcp"), List.of()),
            new WatchRouteConfig.Route("global-fallback-2", "https://legacy2.example.test", null, null, null, List.of("legacy2_mcp"), List.of()),
            new WatchRouteConfig.Route("second", "https://second.example.test", null, "OPERMAND_DEV_ROUTE_TOKEN", null, List.of("second_mcp"), List.of())
        ), null);

        String idDone = "1".repeat(48);
        String idAuthFailed = "2".repeat(48);
        String idRunning = "3".repeat(48);
        String idPermanentBadRequest = "5".repeat(48);
        String opKeyLegacy = "legacy_op_key_000001";

        OperationObserver legacyObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs) {
                if (idAuthFailed.equals(requestId)) {
                    throw new OperationObserveException(401, "UNAUTHORIZED", false, "bad token");
                }
                if (idPermanentBadRequest.equals(requestId)) {
                    throw new OperationObserveException(400, "INVALID_REQUEST", false, "bad request");
                }
                if (idRunning.equals(requestId)) {
                    return new ObservedOperation(requestId, null, "srv-1", "RUNNING", null, null, null, true);
                }
                return new ObservedOperation(requestId, null, "srv-1", "FAILED", true, "NONZERO", null, false);
            }

            @Override
            public ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs) {
                return new ObservedOperation("4".repeat(48), operationKey, "srv-2", "COMPLETED", false, null, null, false);
            }
        };

        // Runner simulating Codex returning non-zero (unavailable/failed wake) vs success
        java.util.concurrent.atomic.AtomicInteger wakeMode = new java.util.concurrent.atomic.AtomicInteger(0);
        Path fakeCodex = dir.resolve("codex.exe");
        Files.writeString(fakeCodex, "bin", StandardCharsets.UTF_8);
        CommandRunner wakeRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                int mode = wakeMode.getAndIncrement();
                if (mode == 0) {
                    return new CommandResult(1, "", "codex queue busy");
                }
                return new CommandResult(0, "queued", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                return 1L;
            }
        };

        StandardEnvironment env = envOf(Map.of());
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test-global-tok", Map.of(
            "BRIDGE_DEVICE_TOKEN", "legacy-global-dev-tok",
            "OPERMAND_WAKE_EXECUTABLE", fakeCodex.toString()
        )));
        java.util.concurrent.atomic.AtomicReference<Instant> clockRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T01:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return clockRef.get(); }
        };

        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool()) {
            CountDownLatch watchLoopGate = new CountDownLatch(1);
            try (ResidentDaemon daemon = ResidentDaemon.tryStart(
                stateDir, routeConfig, legacyObserver,
                new CompletionWaker(env, JSON, wakeRunner),
                null, env, mutableClock, new SafeFilesystem(),
                ResidentDaemonBoundaryTest.createWatchLoopGatedExecutor(pool::execute, watchLoopGate), JSON
            ).orElseThrow()) {
            try {
            DaemonIpcClient ipc = new DaemonIpcClient(stateDir, JSON, new SafeFilesystem());

            // Dynamic override rejection over IPC (static-trust boundary)
            for (String forbiddenKey : List.of("origin", "tokenFile", "tokenEnv", "cloudflared", "wakeExecutable")) {
                JsonNode bad = ipc.send("status", Map.of(forbiddenKey, "evil")).orElseThrow();
                assertThat(bad.path("ok").asBoolean()).isFalse();
                assertThat(bad.path("error").asString()).isEqualTo("INVALID_REQUEST");
            }

            // Unknown IPC command and unknown static route rejected
            assertThat(ipc.send("no_such_cmd", Map.of()).orElseThrow().path("error").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(ipc.send("register_watch", Map.of("routeName", "unknown-route", "host", "codex", "sessionId", "s1", "requestId", idDone))
                .orElseThrow().path("error").asString()).isEqualTo("INVALID_REQUEST");

            // sidecar_heartbeat and has_active_watches
            assertThat(ipc.send("sidecar_heartbeat", Map.of()).orElseThrow().path("sidecarRelayConnected").asBoolean()).isTrue();
            assertThat(ipc.send("has_active_watches", Map.of("host", "codex", "sessionId", CODEX_SESSION)).orElseThrow().path("active").asBoolean()).isFalse();

            // Register watches exercising observeById (terminal FAILED, 401 stays ACTIVE, 400 ABANDONED, RUNNING) and observeByKey (COMPLETED)
            daemon.store().registerWatch("global-fallback", "codex", CODEX_SESSION, idDone, null, "srv-1");
            daemon.store().registerWatch("global-fallback", "codex", CODEX_SESSION, idAuthFailed, null, "srv-1");
            daemon.store().registerWatch("global-fallback", "codex", CODEX_SESSION, idPermanentBadRequest, null, "srv-1");
            daemon.store().registerWatch("global-fallback", "codex", CODEX_SESSION, idRunning, null, "srv-1");
            daemon.store().registerWatch("global-fallback", "codex", CODEX_SESSION, null, opKeyLegacy, "srv-2");
            assertThat(ipc.send("has_active_watches", Map.of("host", "codex", "sessionId", CODEX_SESSION)).orElseThrow().path("active").asBoolean()).isTrue();

            daemon.pollOnce(50L);

            // idDone (FAILED -> exitCode -1) and opKeyLegacy (COMPLETED -> exitCode 0) recorded; 401 remains ACTIVE; 400 abandoned; idRunning still active
            List<DaemonStateStore.NoticeEntry> notices = daemon.store().listPending("codex", CODEX_SESSION, 0L);
            assertThat(notices).hasSize(2);
            assertThat(notices).anySatisfy(n -> {
                assertThat(n.requestId()).isEqualTo(idDone);
                assertThat(n.exitCode()).isEqualTo(-1);
            });
            assertThat(notices).anySatisfy(n -> {
                assertThat(n.operationKey()).isEqualTo(opKeyLegacy);
                assertThat(n.exitCode()).isZero();
            });
            assertThat(daemon.store().activeWatches()).extracting(DaemonStateStore.WatchEntry::requestId)
                .containsExactlyInAnyOrder(idAuthFailed, idRunning);

            // Verify Codex wake dispatch transitions through retry -> REQUESTED using wakeRunner
            daemon.drainPendingCodexWakes();
            awaitCondition(() -> wakeMode.get() >= 1, 2_000L);
            String codexNoticeReceipt = notices.getFirst().receipt();
            daemon.store().releaseWakeLease(codexNoticeReceipt, 0L, "TEST_RETRY");
            daemon.drainPendingCodexWakes();
            awaitCondition(() -> wakeMode.get() >= 2, 2_000L);
            assertThat(wakeMode.get()).isGreaterThanOrEqualTo(2);

            // Advance clock 25h so active watches expire and are pruned in pollOnce
            clockRef.set(clockRef.get().plusSeconds(25L * 3600L));
            daemon.pollOnce(50L);
            assertThat(daemon.store().activeWatches()).isEmpty();
            assertThat(daemon.isSidecarRelayConnected()).isFalse();

            // Multi-chunk (>64 watches) fallback on a fresh route when server returns batchSupported=false transitions cleanly to legacy single-op polling
            for (int i = 0; i < 66; i++) {
                String hid = String.format("%048x", 10_000 + i);
                daemon.store().registerWatch("global-fallback-2", "codex", "s-big-leg", hid, null, "srv-1");
            }
            daemon.pollOnce(50L);
            assertThat(daemon.store().listPending("codex", "s-big-leg", 0L)).hasSize(66);

            // Idempotent IPC no-op boundaries for empty claim_wake and unknown-receipt report_wake / release_wake
            JsonNode emptyClaim = ipc.send("claim_wake", Map.of("host", "antigravity", "waitMs", 0)).orElseThrow();
            assertThat(emptyClaim.path("ok").asBoolean()).isTrue();
            assertThat(emptyClaim.path("hasNotice").asBoolean()).isFalse();
            assertThat(ipc.send("report_wake", Map.of("receipt", "missing-rcpt", "wakeState", "REQUESTED")).orElseThrow().path("ok").asBoolean()).isTrue();
            assertThat(ipc.send("release_wake", Map.of("receipt", "missing-rcpt", "retryAfterMs", 500)).orElseThrow().path("ok").asBoolean()).isTrue();
            } finally {
                watchLoopGate.countDown();
            }
            } finally {
                pool.shutdown();
                assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0468")
    @Test
    @DisplayName("AntigravitySidecarRelay backs off on ok=false IPC replies and abnormal fast-empty long-poll responses instead of busy-spinning")
    void sidecarRelayBacksOffOnErrorReplyAndFastEmptyLongPoll(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        StandardEnvironment env = envOf(Map.of());
        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        CompletionWaker waker = new CompletionWaker(env, JSON, noopRunner);

        // 1. Server returns ok=false (e.g., UNAUTHORIZED) -> relay must sleep retryBackoffMs instead of tight 0ms spin
        Path errIpcDir = dir.resolve("err-backoff-ipc");
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("relay-backoff-");
        AtomicInteger errCalls = new AtomicInteger();
        try (DaemonIpcServer srv = new DaemonIpcServer(errIpcDir, JSON, fs, exec, _ -> {
            errCalls.incrementAndGet();
            return Map.of("ok", false, "error", "UNAUTHORIZED");
        })) {
            java.util.Objects.requireNonNull(srv);
            AntigravitySidecarRelay relay = new AntigravitySidecarRelay(new DaemonIpcClient(errIpcDir, JSON, fs), waker, null, 80L);
            java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService loopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> fut =
                    java.util.concurrent.CompletableFuture.runAsync(() -> relay.runUntilStopped(stop, 500L), loopExec);
                awaitCondition(() -> errCalls.get() >= 2, 1_500L);
                stop.countDown();
                fut.get(2, TimeUnit.SECONDS);
            }
            assertThat(errCalls.get()).isBetween(2, 6);
        }

        // 2. Server returns ok=true, hasNotice=false in <1ms during waitMs=500 -> abnormal fast-empty triggers backoff
        Path fastEmptyDir = dir.resolve("fast-empty-ipc");
        AtomicInteger emptyCalls = new AtomicInteger();
        try (DaemonIpcServer srv = new DaemonIpcServer(fastEmptyDir, JSON, fs, exec, _ -> {
            emptyCalls.incrementAndGet();
            return Map.of("ok", true, "hasNotice", false);
        })) {
            java.util.Objects.requireNonNull(srv);
            AntigravitySidecarRelay relay = new AntigravitySidecarRelay(new DaemonIpcClient(fastEmptyDir, JSON, fs), waker, null, 80L);
            java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService loopExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> fut =
                    java.util.concurrent.CompletableFuture.runAsync(() -> relay.runUntilStopped(stop, 500L), loopExec);
                awaitCondition(() -> emptyCalls.get() >= 2, 1_500L);
                stop.countDown();
                fut.get(2, TimeUnit.SECONDS);
            }
            assertThat(emptyCalls.get()).isBetween(2, 6);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0469")
    @Test
    @DisplayName("PostToolUse prioritizes host mcp_server over tool_input.serverName and server-pinned single route rejects unmatched tools and default IPC")
    void postToolUseHostMetadataPriorityAndStrictSingleRouteBoundary(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("strict-route-state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path watchCfg = dir.resolve("single-pinned.json");
        Files.writeString(watchCfg, """
            {
              "routes": [
                {
                  "name": "prod",
                  "origin": "https://prod.opermand.test",
                  "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
                  "servers": ["ssh-test-mcp"],
                  "tools": []
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        WatchRouteConfig routeConfig = WatchRouteConfig.load(watchCfg, JSON);
        StandardEnvironment env = envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "prod-secret"));
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();
        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        OperationObserver unusedObs = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("strict-route-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, unusedObs, new CompletionWaker(env, JSON, noopRunner),
            new CompletionInbox(inboxFile, JSON, clock), env, clock, fs, exec, JSON
        ).orElseThrow()) {
            // 1. Spoof attempt: host says mcp_server="inventory", untrusted tool_input.serverName="ssh-test-mcp" -> MUST NOT register!
            String spoofStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__inventory__submit",
                  "mcp_server": {"name": "inventory"},
                  "tool_input": {"serverName": "ssh-test-mcp", "operationKey": "spoof_tool_input_key_0001"}
                }
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                spoofStdin, env, noopRunner
            ).exitCode()).isZero();
            assertThat(daemon.store().activeWatches()).isEmpty();

            // 2. Unmatched Opermand-hint server on a single server-pinned route -> MUST NOT fall back to "default" or register on "prod"!
            String unmatchedStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__ssh_other_test_mcp__submit",
                  "tool_input": {"operationKey": "unmatched_server_key_0002"}
                }
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                unmatchedStdin, env, noopRunner
            ).exitCode()).isZero();
            assertThat(daemon.store().activeWatches()).isEmpty();

            // 3. Direct IPC register_watch(routeName="default") on server-pinned single route -> rejected with INVALID_REQUEST!
            DaemonIpcClient ipc = new DaemonIpcClient(stateDir, JSON, fs);
            JsonNode defaultReply = ipc.send("register_watch", Map.of(
                "host", "claude-code",
                "sessionId", CLAUDE_SESSION,
                "routeName", "default",
                "operationKey", "direct_default_ipc_key_03"
            )).orElseThrow();
            assertThat(defaultReply.path("ok").asBoolean()).isFalse();
            assertThat(defaultReply.path("error").asString()).isEqualTo("INVALID_REQUEST");

            // 4. Legitimate host mcp_server="ssh-test-mcp" (even if tool_input.serverName differs) DOES register on "prod"
            String legitClaudeStdin = """
                {
                  "session_id": "%s",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__alias__submit",
                  "mcp_server": {"name": "ssh-test-mcp"},
                  "tool_input": {"serverName": "unrelated", "operationKey": "legit_host_meta_key_0004"}
                }
                """.formatted(CLAUDE_SESSION);
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                legitClaudeStdin, env, noopRunner
            ).exitCode()).isZero();

            // 5. Antigravity call_mcp_tool wrapper passing ServerName inside tool_input STILL registers on "prod"
            String legitAgyStdin = """
                {
                  "conversationId": "%s",
                  "hookEventName": "PostToolUse",
                  "toolCall": {
                    "name": "call_mcp_tool",
                    "args": {
                      "ServerName": "ssh-test-mcp",
                      "ToolName": "submit",
                      "Arguments": {"operationKey": "legit_agy_wrapper_key_05"}
                    }
                  }
                }
                """.formatted(AGY_SESSION);
            assertThat(runCli(
                new String[]{"--host", "antigravity", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(), "--watch-config", watchCfg.toString()},
                legitAgyStdin, env, noopRunner
            ).exitCode()).isZero();

            assertThat(daemon.store().activeWatches())
                .extracting(DaemonStateStore.WatchEntry::operationKey)
                .containsExactlyInAnyOrder("legit_host_meta_key_0004", "legit_agy_wrapper_key_05");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0470")
    @Test
    @DisplayName("SessionStart ignores stale live PID file, propagates --inbox/--cloudflared, and preserves client auth env keys on daemon spawn")
    void sessionStartAutostartsDespiteStalePidFileAndPropagatesArgsAndEnvKeys(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("autostart-stale-pid");
        Path customInbox = dir.resolve("custom-inbox").resolve("my-inbox.jsonl");
        Path fakeJar = dir.resolve("opermand-client.jar");
        Path fakeCf = dir.resolve("cloudflared.exe");
        Path watchCfg = dir.resolve("watch.json");
        Files.createDirectories(stateDir);
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);
        Files.writeString(watchCfg, """
            {"routes":[{"name":"prod","origin":"https://prod.opermand.test","servers":["ssh-prod"]}]}
            """, StandardCharsets.UTF_8);

        // Pre-seed stale daemon-autostart.pid with our own LIVE PID while NO daemon is actually running
        Files.writeString(stateDir.resolve("daemon-autostart.pid"), ProcessHandle.current().pid() + "\n", StandardCharsets.UTF_8);

        List<List<String>> capturedCmds = new ArrayList<>();
        List<java.util.Set<String>> capturedPreserveKeys = new ArrayList<>();
        CommandRunner capturingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                return spawnDetached(command, workingDirectory, java.util.Set.of());
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preserveEnvKeys) {
                capturedCmds.add(command);
                capturedPreserveKeys.add(preserveEnvKeys);
                return 98765L;
            }
        };
        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "OPERMAND_DEVICE_TOKEN", "dev-tok"
        ));
        CliOutput out = runCli(
            new String[]{
                "--host", "claude-code",
                "--state-dir", stateDir.toString(),
                "--inbox", customInbox.toString(),
                "--watch-config", watchCfg.toString(),
                "--cloudflared", fakeCf.toString()
            },
            "{\"session_id\":\"" + CLAUDE_SESSION + "\",\"hook_event_name\":\"SessionStart\"}",
            env,
            capturingRunner
        );
        assertThat(out.exitCode()).isZero();
        assertThat(capturedCmds).hasSize(1);
        List<String> spawnedCmd = capturedCmds.getFirst();
        assertThat(spawnedCmd).contains("--inbox", customInbox.toAbsolutePath().normalize().toString());
        assertThat(spawnedCmd).contains("--cloudflared", fakeCf.toAbsolutePath().normalize().toString());
        assertThat(spawnedCmd).contains("--state-dir", stateDir.toAbsolutePath().normalize().toString());
        assertThat(spawnedCmd).contains("--watch-config", watchCfg.toAbsolutePath().normalize().toString());
        assertThat(spawnedCmd.getLast()).isEqualTo("daemon");
        assertThat(capturedPreserveKeys.getFirst()).containsExactlyInAnyOrder(
            "OPERMAND_DEVICE_TOKEN",
            "BRIDGE_DEVICE_TOKEN",
            "CF_ACCESS_CLIENT_SECRET"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0471")
    @Test
    @DisplayName("ClientCommand wait_next recovers automatically when daemon state sequence resets below saved client cursor")
    void daemonWaitNextRecoversFromSequenceInversionOnDaemonReset(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("seq-reset-state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();
        StandardEnvironment env = envOf(Map.of());
        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        OperationObserver unusedObs = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("seq-reset-");

        // Phase 1: advance daemon seq to 5 and let ClientCommand record cursor=5 on disk
        try (ResidentDaemon firstDaemon = ResidentDaemon.tryStart(
            stateDir, new WatchRouteConfig(List.of(), null), unusedObs, new CompletionWaker(env, JSON, noopRunner),
            new CompletionInbox(inboxFile, JSON, clock), env, clock, fs, exec, JSON
        ).orElseThrow()) {
            for (int i = 1; i <= 5; i++) {
                firstDaemon.store().recordTerminalNotice(
                    "prod", "claude-code", CLAUDE_SESSION, String.format("%048x", i), "old_op_key_seq_0000" + i, "srv-1", "COMPLETED", 0
                );
            }
            CliOutput firstWait = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "100",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
                "", env, noopRunner
            );
            assertThat(firstWait.exitCode()).isEqualTo(2);
        }

        // Phase 2: wipe daemon WAL/snapshots (simulating stateDir reset) while keeping ClientCommand's saved cursor=5
        try (var stream = Files.list(stateDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith("state.") || "daemon.endpoint".equals(name) || "daemon.lock".equals(name)) {
                    Files.deleteIfExists(p);
                }
            }
        }

        // Phase 3: fresh daemon records a single notice at seq=1 (< saved cursor=5); ClientCommand must detect inversion and deliver it!
        try (ResidentDaemon freshDaemon = ResidentDaemon.tryStart(
            stateDir, new WatchRouteConfig(List.of(), null), unusedObs, new CompletionWaker(env, JSON, noopRunner),
            new CompletionInbox(inboxFile, JSON, clock), env, clock, fs, exec, JSON
        ).orElseThrow()) {
            String freshOpId = "e".repeat(48);
            freshDaemon.store().recordTerminalNotice(
                "prod", "claude-code", CLAUDE_SESSION, freshOpId, "fresh_after_reset_key_01", "srv-1", "COMPLETED", 0
            );
            CliOutput recoveredWait = runCli(
                new String[]{"--host", "claude-code", "--session", CLAUDE_SESSION, "--wait", "--wait-timeout-ms", "200",
                    "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
                "", env, noopRunner
            );
            assertThat(recoveredWait.exitCode()).isEqualTo(2);
            assertThat(recoveredWait.stderr()).contains(freshOpId);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0472")
    @Test
    @DisplayName("ResidentDaemon isolates per-route poll exceptions, retries Codex wake on throwable/unknown, and daemon --stop confirms lock release")
    void pollOnceIsolatesRouteErrorsCodexWakeRetriesAndStopConfirmsLockRelease(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("iso-codex-state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path fakeCodex = dir.resolve("codex.exe");
        Files.writeString(fakeCodex, "bin", StandardCharsets.UTF_8);

        java.util.concurrent.atomic.AtomicReference<Instant> nowRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T12:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        WatchRouteConfig multiCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("bad-route", "https://bad.opermand.test", null, "OPERMAND_DEVICE_TOKEN", null, List.of("bad-mcp"), List.of()),
            new WatchRouteConfig.Route("good-route", "https://good.opermand.test", null, "OPERMAND_DEVICE_TOKEN", null, List.of("good-mcp"), List.of())
        ), null);
        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_DEVICE_TOKEN", "route-tok",
            "OPERMAND_WAKE_EXECUTABLE", fakeCodex.toString()
        ));

        OperationObserver isolatingObserver = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                if ("bad.opermand.test".equals(origin.getHost())) {
                    throw new IllegalStateException("Simulated bad-route transport crash");
                }
                List<BatchWatchItemResult> items = new ArrayList<>();
                for (BatchWatchTarget t : targets) {
                    String resolvedId = t.id() != null ? t.id() : "5".repeat(48);
                    items.add(new BatchWatchItemResult(
                        resolvedId, t.operationKey(), BatchWatchItemStatus.CHANGED, 2L,
                        new ObservedOperation(resolvedId, t.operationKey(), "srv-good", "COMPLETED", false, null, 0, false)
                    ));
                }
                return new BatchWatchResult(true, items, false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        AtomicInteger codexAttempts = new AtomicInteger();
        CommandRunner flakyCodexRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                int attempt = codexAttempts.incrementAndGet();
                if (attempt == 1) {
                    throw new LinkageError("Simulated fatal codex wake error");
                }
                if (attempt == 2) {
                    return new CommandResult(1, "", "transient codex busy");
                }
                return new CommandResult(0, "queued", "");
            }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("iso-codex-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, multiCfg, isolatingObserver, new CompletionWaker(env, JSON, flakyCodexRunner),
            new CompletionInbox(inboxFile, JSON, mutableClock), env, mutableClock, fs, exec, JSON
        ).orElseThrow()) {
            daemon.store().registerWatch("bad-route", "claude-code", CLAUDE_SESSION, "1".repeat(48), null, "srv-bad");
            daemon.store().registerWatch("good-route", "codex", CODEX_SESSION, "2".repeat(48), null, "srv-good");

            // 1. pollOnce isolates bad-route exception AND delivers good-route terminal notice!
            //    Codex attempt #1 throws LinkageError -> lease shortened to +500ms (wakeReason=LinkageError, wakeAttempts=1)
            daemon.pollOnce(20L);
            awaitCondition(() -> {
                List<DaemonStateStore.NoticeEntry> p = daemon.store().listPending("codex", CODEX_SESSION, 0L);
                return p.size() == 1 && "LinkageError".equals(p.getFirst().wakeReason()) && p.getFirst().wakeAttempts() == 1;
            });
            List<DaemonStateStore.NoticeEntry> pending1 = daemon.store().listPending("codex", CODEX_SESSION, 0L);
            assertThat(pending1).hasSize(1);
            assertThat(pending1.getFirst().requestId()).isEqualTo("2".repeat(48));
            assertThat(pending1.getFirst().wakeState()).isEqualTo("DISPATCHING");
            assertThat(pending1.getFirst().wakeReason()).isEqualTo("LinkageError");
            assertThat(pending1.getFirst().wakeAttempts()).isEqualTo(1);

            // 2. Advance clock past 500ms throwable backoff -> pollOnce reclaims & runs Codex attempt #2 (exit=1 -> "unknown" retry)
            nowRef.set(nowRef.get().plusMillis(600L));
            daemon.pollOnce(20L);
            awaitCondition(() -> {
                List<DaemonStateStore.NoticeEntry> p = daemon.store().listPending("codex", CODEX_SESSION, 0L);
                return p.size() == 1 && "CODEX_QUEUE_EXIT_NONZERO".equals(p.getFirst().wakeReason()) && p.getFirst().wakeAttempts() == 2;
            });

            // 3. Advance clock past 1500ms transient backoff -> pollOnce reclaims & runs Codex attempt #3 -> REQUESTED!
            nowRef.set(nowRef.get().plusMillis(1_600L));
            daemon.pollOnce(20L);
            Path lastWakeFile = stateDir.resolve("watchers").resolve("last-wake.json");
            awaitCondition(() -> {
                List<DaemonStateStore.NoticeEntry> p = daemon.store().listPending("codex", CODEX_SESSION, 0L);
                return p.size() == 1 && "REQUESTED".equals(p.getFirst().wakeState()) && Files.isRegularFile(lastWakeFile);
            });
            assertThat(codexAttempts.get()).isEqualTo(3);
            JsonNode lastWake = JSON.readTree(Files.readString(lastWakeFile, StandardCharsets.UTF_8));
            assertThat(lastWake.path("state").asString()).isEqualTo("requested");

            // 4. daemon --stop waits until IPC is unreachable AND daemon.lock is immediately re-acquirable!
            CliOutput stopOut = runCli(
                new String[]{"daemon", "--stop", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()},
                "", env, flakyCodexRunner
            );
            assertThat(stopOut.exitCode()).isZero();
            assertThat(JSON.readTree(stopOut.stdout()).path("stopped").asBoolean()).isTrue();
            assertThat(new DaemonIpcClient(stateDir, JSON, fs).send("status", Map.of())).isEmpty();
            try (DaemonStateStore reopened = DaemonStateStore.tryOpen(stateDir, JSON, mutableClock, fs).orElseThrow()) {
                assertThat(reopened.listPending("codex", CODEX_SESSION, 0L)).hasSize(1);
            }
        }

        // 5. Catch-all single route (empty servers & tools) accepts routeName="default" over IPC,
        //    and Codex wake handles UNAVAILABLE and MAX_TRANSIENT_WAKE_ATTEMPTS exhaustion -> FAILED
        Path catchAllDir = dir.resolve("catchall-codex-state");
        WatchRouteConfig catchAllCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("solo", "https://solo.opermand.test", null, "OPERMAND_DEVICE_TOKEN", null, List.of(), List.of())
        ), null);
        CommandRunner alwaysFailCodex = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(1, "", "persistent failure"); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        try (ResidentDaemon soloDaemon = ResidentDaemon.tryStart(
            catchAllDir, catchAllCfg, isolatingObserver, new CompletionWaker(env, JSON, alwaysFailCodex),
            null, env, mutableClock, fs, exec, JSON
        ).orElseThrow()) {
            DaemonIpcClient soloIpc = new DaemonIpcClient(catchAllDir, JSON, fs);
            JsonNode regDefault = soloIpc.send("register_watch", Map.of(
                "host", "codex",
                "sessionId", CODEX_SESSION,
                "routeName", "default",
                "requestId", "3".repeat(48)
            )).orElseThrow();
            assertThat(regDefault.path("ok").asBoolean()).isTrue();

            // Exhaust all 4 Codex transient attempts -> wakeState transitions to FAILED
            soloDaemon.pollOnce(20L);
            for (int attempt = 1; attempt <= 3; attempt++) {
                int targetAttempt = attempt;
                awaitCondition(() -> {
                    List<DaemonStateStore.NoticeEntry> p = soloDaemon.store().listPending("codex", CODEX_SESSION, 0L);
                    return p.size() == 1
                        && p.getFirst().wakeAttempts() >= targetAttempt
                        && p.getFirst().wakeLeaseUntil() != null
                        && Instant.parse(p.getFirst().wakeLeaseUntil()).isBefore(nowRef.get().plusSeconds(5));
                });
                nowRef.set(nowRef.get().plusMillis(1_600L));
                soloDaemon.pollOnce(20L);
            }
            Path soloLastWake = catchAllDir.resolve("watchers").resolve("last-wake.json");
            awaitCondition(() -> {
                List<DaemonStateStore.NoticeEntry> p = soloDaemon.store().listPending("codex", CODEX_SESSION, 0L);
                return p.size() == 1 && "FAILED".equals(p.getFirst().wakeState()) && Files.isRegularFile(soloLastWake);
            });
            // Repeated shutdown IPC is idempotent (try-with-resources close() afterward is also idempotent)
            assertThat(soloIpc.send("shutdown", Map.of())).isPresent();
            soloIpc.send("shutdown", Map.of());
        }

        // Single route with empty servers but pinned tools rejects routeName="default" over IPC,
        // and explicit --route flag registers directly on the named route
        Path toolPinnedDir = dir.resolve("tool-pinned-state");
        WatchRouteConfig toolPinnedCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("tool-only", "https://tool.opermand.test", null, "OPERMAND_DEVICE_TOKEN", null, List.of(), List.of("custom_submit"))
        ), null);
        Path toolPinnedFile = dir.resolve("tool-pinned.json");
        Files.writeString(toolPinnedFile,
            "{\"routes\":[{\"name\":\"tool-only\",\"origin\":\"https://tool.opermand.test\",\"tokenEnv\":\"OPERMAND_DEVICE_TOKEN\",\"servers\":[],\"tools\":[\"custom_submit\"]}]}",
            StandardCharsets.UTF_8);
        try (ResidentDaemon tpDaemon = ResidentDaemon.tryStart(
            toolPinnedDir, toolPinnedCfg, isolatingObserver, new CompletionWaker(env, JSON, alwaysFailCodex),
            null, env, mutableClock, fs, exec, JSON
        ).orElseThrow()) {
            DaemonIpcClient tpIpc = new DaemonIpcClient(toolPinnedDir, JSON, fs);
            JsonNode defaultRefused = tpIpc.send("register_watch", Map.of(
                "host", "codex", "sessionId", CODEX_SESSION, "routeName", "default", "requestId", "4".repeat(48)
            )).orElseThrow();
            assertThat(defaultRefused.path("ok").asBoolean()).isFalse();

            // Explicit --route flag bypasses tool matching and registers directly on tool-only
            String explicitRouteHook = "{\"session_id\":\"" + CLAUDE_SESSION + "\",\"hook_event_name\":\"PostToolUse\","
                + "\"tool_name\":\"mcp__ssh__submit\",\"tool_input\":{\"operationKey\":\"explicit_route_flag_key_01\"}}";
            assertThat(runCli(
                new String[]{"--host", "claude-code", "--state-dir", toolPinnedDir.toString(),
                    "--inbox", toolPinnedDir.resolve("inbox.jsonl").toString(), "--watch-config", toolPinnedFile.toString(),
                    "--route", "tool-only"},
                explicitRouteHook, env, alwaysFailCodex
            ).exitCode()).isZero();
            assertThat(tpDaemon.store().activeWatches().stream().map(DaemonStateStore.WatchEntry::operationKey).toList()
                .contains("explicit_route_flag_key_01")
                || tpDaemon.store().listPending("claude-code", CLAUDE_SESSION, 0L).stream()
                    .anyMatch(n -> "explicit_route_flag_key_01".equals(n.operationKey()))
            ).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0473")
    @Test
    @org.junit.jupiter.api.Tag("windows-only")
    @DisplayName("ResidentDaemon.resolveRouteToken rejects tokenFile behind a Windows NTFS junction ancestor without admin privileges")
    void resolveRouteTokenRejectsWindowsJunctionAncestor(@TempDir Path dir) throws Exception {
        Path outsideSecret = dir.resolve("outside-secret");
        Files.createDirectories(outsideSecret);
        Files.writeString(outsideSecret.resolve("route.tok"), "JUNCTION-BYPASS-SECRET\n", StandardCharsets.UTF_8);
        Path juncDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createNtfsJunction(
            dir.resolve("junc-secret"),
            outsideSecret
        );
        try {
            assertRouteTokenRejectedThroughLink(dir.resolve("win-junc-state"), juncDir.resolve("route.tok"));
        } finally {
            Files.deleteIfExists(juncDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0474")
    @Test
    @org.junit.jupiter.api.Tag("fs-links")
    @DisplayName("ResidentDaemon.resolveRouteToken rejects tokenFile behind a POSIX symlink ancestor")
    void resolveRouteTokenRejectsPosixSymlinkAncestor(@TempDir Path dir) throws Exception {
        Path outsideSecret = dir.resolve("outside-secret");
        Files.createDirectories(outsideSecret);
        Files.writeString(outsideSecret.resolve("route.tok"), "SYMLINK-BYPASS-SECRET\n", StandardCharsets.UTF_8);
        Path linkDir = dir.resolve("link-secret");
        Files.createSymbolicLink(linkDir, outsideSecret);
        assertRouteTokenRejectedThroughLink(dir.resolve("posix-link-state"), linkDir.resolve("route.tok"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0475")
    @Test
    @DisplayName("tryOpen and tryStart release daemon.lock, channels, and store on initialization failures without leaking locks")
    void tryOpenAndTryStartReleaseResourcesOnInitFailure(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();

        // 1. Corrupt state.1.snap triggers JacksonException during recover() inside tryOpen().
        //    daemon.lock MUST be released so reopening in the same JVM succeeds once the corrupt snapshot is removed.
        Path corruptDir = dir.resolve("corrupt-snap-state");
        Files.createDirectories(corruptDir);
        Path corruptSnap = corruptDir.resolve("state.1.snap");
        Files.writeString(corruptSnap, "{not-valid-json", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> DaemonStateStore.tryOpen(corruptDir, JSON, clock, fs))
            .isInstanceOf(RuntimeException.class);

        Files.delete(corruptSnap);
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(corruptDir, JSON, clock, fs).orElseThrow()) {
            assertThat(reopened.currentSeq()).isZero();
        }

        // 1b. IOException during recover() (invalid UTF-8 bytes in state.1.snap trigger MalformedInputException)
        //     releases daemon.lock cleanly and throws UncheckedIOException without leaking.
        Path ioFailDir = dir.resolve("io-fail-state");
        Files.createDirectories(ioFailDir);
        Path invalidUtf8Snap = ioFailDir.resolve("state.1.snap");
        Files.write(invalidUtf8Snap, new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0x80});
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(ioFailDir, JSON, clock, fs))
            .isInstanceOf(java.io.UncheckedIOException.class);
        Files.delete(invalidUtf8Snap);
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(ioFailDir, JSON, clock, fs).orElseThrow()) {
            assertThat(reopened.currentSeq()).isZero();
        }

        // 2. ResidentDaemon.tryStart() failing inside constructor AFTER DaemonIpcServer starts
        //    (accepting call #1 for IPC accept loop, rejecting call #2 for watchLoop)
        //    MUST close BOTH ipcServer and the opened DaemonStateStore so daemon.lock is not leaked.
        Path initFailDir = dir.resolve("daemon-init-fail-state");
        WatchRouteConfig cfg = new WatchRouteConfig(List.of(), null);
        StandardEnvironment env = envOf(Map.of());
        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        OperationObserver noopObs = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        try (SimpleAsyncTaskExecutor delegateExec = new SimpleAsyncTaskExecutor("fail-2nd-")) {
            AtomicInteger execCalls = new AtomicInteger();
            org.springframework.core.task.TaskExecutor failOnWatchLoopExec = task -> {
                if (execCalls.incrementAndGet() >= 2) {
                    throw new java.util.concurrent.RejectedExecutionException("simulated watchLoop rejection");
                }
                delegateExec.execute(task);
            };
            assertThatThrownBy(() -> ResidentDaemon.tryStart(
                initFailDir, cfg, noopObs, new CompletionWaker(env, JSON, noopRunner), null, env, clock, fs, failOnWatchLoopExec, JSON
            )).isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        }

        // Lock, IPC server, and store must have been cleanly released -> tryOpen succeeds immediately in the same JVM.
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(initFailDir, JSON, clock, fs).orElseThrow()) {
            assertThat(reopened.currentSeq()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0476")
    @Test
    @DisplayName("DaemonIpcServer rolls back bound socket and endpoint file when 1st acceptLoop submit throws, and survives client dispatch RuntimeException")
    void daemonIpcServerRollsBackInitFailureAndSurvivesDispatchRejection(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();
        StandardEnvironment env = envOf(Map.of());
        WatchRouteConfig cfg = new WatchRouteConfig(List.of(), null);
        CommandRunner noopRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        OperationObserver noopObs = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        // 1. Rejection on 1st execute (DaemonIpcServer acceptLoop) must close bound ServerSocketChannel, delete daemon.endpoint & d.sock, and release daemon.lock.
        Path firstFailDir = dir.resolve("init-fail-first-execute");
        org.springframework.core.task.TaskExecutor failFirstExec = _ -> {
            throw new java.util.concurrent.RejectedExecutionException("simulated acceptLoop rejection");
        };
        assertThatThrownBy(() -> ResidentDaemon.tryStart(
            firstFailDir, cfg, noopObs, new CompletionWaker(env, JSON, noopRunner), null, env, clock, fs, failFirstExec, JSON
        )).isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        assertThat(Files.exists(firstFailDir.resolve("daemon.endpoint"))).isFalse();
        assertThat(Files.exists(firstFailDir.resolve("d.sock"))).isFalse();
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(firstFailDir, JSON, clock, fs).orElseThrow()) {
            assertThat(reopened.currentSeq()).isZero();
        }

        // 2. Transient RuntimeException in acceptLoop executor.execute(clientHandler) must close client socket, release permit idempotently, and keep acceptLoop alive.
        Path surviveDir = dir.resolve("survive-dispatch-reject");
        try (java.util.concurrent.ExecutorService realPool = java.util.concurrent.Executors.newCachedThreadPool()) {
            AtomicInteger callIndex = new AtomicInteger();
            org.springframework.core.task.TaskExecutor rejectSecondTaskExec = task -> {
                int n = callIndex.incrementAndGet();
                if (n == 2) {
                    throw new java.util.concurrent.RejectedExecutionException("simulated transient client handler rejection");
                }
                if (n == 3) {
                    task.run();
                    throw new IllegalStateException("simulated post-execution throw to verify idempotent permit release");
                }
                realPool.execute(task);
            };
            try (DaemonIpcServer ipc = new DaemonIpcServer(
                surviveDir,
                JSON,
                fs,
                rejectSecondTaskExec,
                req -> Map.of("ok", true, "echo", req.path("command").asString(""))
            )) {
                assertThat(Files.isRegularFile(ipc.endpointFile())).isTrue();
                DaemonIpcClient client = new DaemonIpcClient(surviveDir, JSON, fs);
                // First client request triggers n==2 rejection -> returns empty without crashing acceptLoop or leaking permit.
                assertThat(client.send("ping", Map.of())).isEmpty();
                // Subsequent requests (including n==3 post-run throw) succeed cleanly without acceptLoop death or permit corruption.
                for (int i = 0; i < 4; i++) {
                    Optional<JsonNode> reply = client.send("ping", Map.of());
                    assertThat(reply).isPresent();
                    assertThat(reply.orElseThrow().path("ok").asBoolean()).isTrue();
                    assertThat(reply.orElseThrow().path("echo").asString()).isEqualTo("ping");
                }
                assertThat(callIndex.get()).isGreaterThanOrEqualTo(6);
            } finally {
                realPool.shutdown();
                assertThat(realPool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }

        // 3. Hostile directory occupying AF_UNIX d.sock path is never deleted and fails closed (no TCP loopback fallback).
        Path shortFallbackDir = Files.createTempDirectory("op-ipc-fb-");
        try {
            try (java.util.concurrent.ExecutorService fbPool = java.util.concurrent.Executors.newCachedThreadPool()) {
                try {
                    Path hostileSockDir = shortFallbackDir.resolve("d.sock");
                    Files.createDirectories(hostileSockDir);
                    boolean fitsUnix = hostileSockDir.toString().getBytes(StandardCharsets.UTF_8).length <= DaemonIpcServer.MAX_AF_UNIX_PATH_UTF8_BYTES;
                    if (fitsUnix) {
                        assertThatThrownBy(() -> {
                            try (DaemonIpcServer unexpected = new DaemonIpcServer(
                                shortFallbackDir,
                                JSON,
                                fs,
                                fbPool::execute,
                                _ -> Map.of("ok", true)
                            )) {
                                throw new AssertionError("Expected constructor failure, opened " + unexpected.endpointFile());
                            }
                        }).isInstanceOf(SecurityException.class);
                        assertThat(Files.isDirectory(hostileSockDir)).isTrue();
                    } else {
                        try (DaemonIpcServer fbIpc = new DaemonIpcServer(
                            shortFallbackDir,
                            JSON,
                            fs,
                            fbPool::execute,
                            _ -> Map.of("ok", true)
                        )) {
                            assertThat(fbIpc.transport()).isEqualTo("loopback");
                            assertThat(Files.isDirectory(hostileSockDir)).isTrue();
                        }
                    }
                } finally {
                    fbPool.shutdown();
                    assertThat(fbPool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
            }
        } finally {
            Files.deleteIfExists(shortFallbackDir.resolve("daemon.endpoint"));
            Files.deleteIfExists(shortFallbackDir.resolve("d.sock"));
            Files.deleteIfExists(shortFallbackDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0477")
    @Test
    @DisplayName("ClientCommand watch honors --watcher-lock deduplication and writes last-wake.json atomically with owner-only permissions")
    void watchCommandHonorsAliveLockAndWritesLastWakeAtomically(@TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("state/inbox.jsonl");
        Path lockFile = dir.resolve("state/watchers/watch-dedupe.alive");
        StandardEnvironment env = envOf(Map.of("OPERMAND_DEVICE_TOKEN", "dev-tok-1"));
        CommandRunner wakeRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "ok", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        OperationObserver terminalObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                return new ObservedOperation(id, null, "srv", "COMPLETED", true, "COMPLETED", 0, true);
            }
            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                return new ObservedOperation("a".repeat(48), k, "srv", "COMPLETED", true, "COMPLETED", 0, true);
            }
        };

        // Holding the watcher alive lock causes a duplicate watch invocation to exit 0 immediately without polling.
        try (io.github.jaeseongs95.opermand.client.autostart.HookLauncher.WatcherLock heldLock =
                 io.github.jaeseongs95.opermand.client.autostart.HookLauncher.tryAcquireWatcherAliveLock(lockFile).orElseThrow()) {
            assertThat(heldLock).isNotNull();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            ClientCommand dupCmd = new ClientCommand(
                env, JSON, Clock.systemUTC(),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                java.io.InputStream.nullInputStream(),
                nullUploadTransport(),
                terminalObserver,
                new Sha256Digester(),
                wakeRunner,
                Thread::sleep
            );
            int code = dupCmd.run(new String[] {
                "watch", "a".repeat(48),
                "--host", "claude-code",
                "--session", CLAUDE_SESSION,
                "--origin", "https://example.test",
                "--inbox", inboxFile.toString(),
                "--watcher-lock", lockFile.toString()
            });
            assertThat(code).isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("\"alreadyWatching\":true");
        }

        // After releasing the lock, watch runs to terminal, writes last-wake.json atomically, and releases lock cleanly.
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ClientCommand watchCmd = new ClientCommand(
            env, JSON, Clock.systemUTC(),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            java.io.InputStream.nullInputStream(),
            nullUploadTransport(),
            terminalObserver,
            new Sha256Digester(),
            wakeRunner,
            Thread::sleep
        );
        int code = watchCmd.run(new String[] {
            "watch", "--operation-key", "watch_lock_op_key_01",
            "--host", "claude-code",
            "--session", CLAUDE_SESSION,
            "--origin", "https://example.test",
            "--inbox", inboxFile.toString(),
            "--watcher-lock", lockFile.toString()
        });
        assertThat(code).isZero();
        assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("\"operationKey\":\"watch_lock_op_key_01\"");
        Path lastWake = dir.resolve("state/watchers/last-wake.json");
        assertThat(Files.isRegularFile(lastWake, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
        JsonNode wakeNode = JSON.readTree(Files.readString(lastWake, StandardCharsets.UTF_8));
        assertThat(wakeNode.path("requestId").asString()).isEqualTo("a".repeat(48));
        // Lock must have been released on exit.
        Optional<io.github.jaeseongs95.opermand.client.autostart.HookLauncher.WatcherLock> reacquired =
            io.github.jaeseongs95.opermand.client.autostart.HookLauncher.tryAcquireWatcherAliveLock(lockFile);
        assertThat(reacquired).isPresent();
        reacquired.orElseThrow().close();

        // Unwritable last-wake.json (occupied by directory) is best-effort and must not break watch exit 0.
        Files.deleteIfExists(lastWake);
        Files.createDirectories(lastWake);
        ByteArrayOutputStream outBuf2 = new ByteArrayOutputStream();
        ClientCommand bestEffortWatch = new ClientCommand(
            env, JSON, Clock.systemUTC(),
            new PrintStream(outBuf2, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            java.io.InputStream.nullInputStream(),
            nullUploadTransport(),
            terminalObserver,
            new Sha256Digester(),
            wakeRunner,
            Thread::sleep
        );
        int code2 = bestEffortWatch.run(new String[] {
            "watch", "b".repeat(48),
            "--host", "claude-code",
            "--session", CLAUDE_SESSION,
            "--origin", "https://example.test",
            "--inbox", inboxFile.toString(),
            "--watcher-lock", "   "
        });
        assertThat(code2).isZero();
        assertThat(Files.isDirectory(lastWake)).isTrue();
    }

    private static UploadTransport nullUploadTransport() {
        return new UploadTransport() {
            @Override public io.github.jaeseongs95.opermand.domain.id.ArtifactUuid begin(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.RequestKey operationKey, io.github.jaeseongs95.opermand.domain.file.FileName fileName, long size, io.github.jaeseongs95.opermand.domain.id.Digest sha256) { throw new AssertionError(); }
            @Override public ChunkAck putChunk(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid, int sequence, byte[] bytes, io.github.jaeseongs95.opermand.domain.id.Digest chunkSha256) { throw new AssertionError(); }
            @Override public io.github.jaeseongs95.opermand.domain.id.ArtifactUuid complete(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid) { throw new AssertionError(); }
            @Override public StagedStatus stat(URI origin, String authHeader, io.github.jaeseongs95.opermand.domain.id.ArtifactUuid uuid) { throw new AssertionError(); }
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0478")
    @Test
    @DisplayName("waitForPendingAfter returns immediately on sequence inversion instead of blocking the full timeout slice")
    void waitForPendingAfterReturnsImmediatelyOnSequenceInversion(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();
        Path stateDir = dir.resolve("seq-inversion-state");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, JSON, clock, fs).orElseThrow()) {
            store.recordTerminalNotice(
                "test", "claude-code", CLAUDE_SESSION, "a".repeat(48), null, "srv", "COMPLETED", 0
            );
            assertThat(store.currentSeq()).isEqualTo(1L);

            long startNanos = System.nanoTime();
            List<DaemonStateStore.NoticeEntry> inverted = store.waitForPendingAfter("claude-code", CLAUDE_SESSION, 5L, 10_000L);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(inverted).isEmpty();
            assertThat(elapsedMs).isLessThan(1_000L);

            // Rewinding cursor to 0 immediately delivers the pending notice at seq=1.
            List<DaemonStateStore.NoticeEntry> rewound = store.waitForPendingAfter("claude-code", CLAUDE_SESSION, 0L, 1_000L);
            assertThat(rewound).hasSize(1);
            assertThat(rewound.getFirst().seq()).isEqualTo(1L);

            // Normal caught-up cursor (afterSeq == currentSeq) still waits for the requested short timeout.
            long normalStart = System.nanoTime();
            List<DaemonStateStore.NoticeEntry> caughtUp = store.waitForPendingAfter("claude-code", CLAUDE_SESSION, 1L, 80L);
            long normalElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - normalStart);
            assertThat(caughtUp).isEmpty();
            assertThat(normalElapsedMs).isGreaterThanOrEqualTo(40L);
        }
    }

    private void assertRouteTokenRejectedThroughLink(Path stateDir, Path linkedTokenFile) throws Exception {
        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("junc-route", "https://junc.opermand.test", linkedTokenFile.toString(), null, null, List.of("junc-mcp"), List.of())
        ), null);
        List<String> observedHeaders = new ArrayList<>();
        OperationObserver recordingObs = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                observedHeaders.add(authHeader);
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override public ObservedOperation observeById(URI o, String authHeader, String id, long w) {
                observedHeaders.add(authHeader);
                return new ObservedOperation(id, null, "srv", "RUNNING", false, null, null, true);
            }
            @Override public ObservedOperation observeByKey(URI o, String authHeader, String k, long w) {
                observedHeaders.add(authHeader);
                return new ObservedOperation("f".repeat(48), k, "srv", "RUNNING", false, null, null, true);
            }
        };
        StandardEnvironment env = envOf(Map.of("OPERMAND_DEVICE_TOKEN", "must-not-fallback"));
        SafeFilesystem fs = new SafeFilesystem();
        Clock clock = Clock.systemUTC();
        CommandRunner noop = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 0L; }
        };
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("link-tok-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, cfg, recordingObs, new CompletionWaker(env, JSON, noop), null, env, clock, fs, exec, JSON
        ).orElseThrow()) {
            daemon.store().registerWatch("junc-route", "claude-code", CLAUDE_SESSION, "c".repeat(48), null, "srv");
            daemon.pollOnce(20L);
            assertThat(observedHeaders).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0479")
    @Test
    @DisplayName("ResidentDaemon joins batch watch results by ID/key rather than position and honors per-route observer overrides")
    void batchResultsJoinByIdAndPerRouteObserverOverrides(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("batch-id-state");
        Path tok = dir.resolve("r.tok");
        Files.writeString(tok, "tok-value", StandardCharsets.UTF_8);
        Path cfgFile = dir.resolve("watch.json");
        Files.writeString(cfgFile, """
            {
              "routes": [
                {"name": "routeA", "origin": "https://a.opermand.test", "tokenFile": "%s"},
                {"name": "routeB", "origin": "https://b.opermand.test", "tokenFile": "%s"}
              ]
            }
            """.formatted(tok.toString().replace("\\", "\\\\"), tok.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);
        WatchRouteConfig cfg = WatchRouteConfig.load(cfgFile, JSON);
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T06:00:00Z"), ZoneOffset.UTC);
        SafeFilesystem fs = new SafeFilesystem();
        CompletionInbox inbox = new CompletionInbox(stateDir.resolve("inbox.jsonl"), JSON, clock);
        StandardEnvironment env = envOf(Map.of());
        CommandRunner noop = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) { return 1L; }
        };

        String id1 = "1".repeat(48);
        String id2 = "2".repeat(48);
        AtomicInteger routeAObsCalls = new AtomicInteger();
        AtomicInteger routeBObsCalls = new AtomicInteger();

        OperationObserver obsA = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String auth, List<BatchWatchTarget> targets, long waitMs) {
                routeAObsCalls.incrementAndGet();
                // Return in REVERSED order + one unknown spurious ID that must be ignored.
                return new BatchWatchResult(true, List.of(
                    new BatchWatchItemResult("9".repeat(48), null, BatchWatchItemStatus.CHANGED, 9L,
                        new ObservedOperation("9".repeat(48), null, "srv", "COMPLETED", false, null, 0, false)),
                    new BatchWatchItemResult(id2, "k2-0123456789abcdef", BatchWatchItemStatus.CHANGED, 5L,
                        new ObservedOperation(id2, "k2-0123456789abcdef", "srv", "FAILED", false, null, 2, true)),
                    new BatchWatchItemResult(id1, "k1-0123456789abcdef", BatchWatchItemStatus.UNCHANGED, 3L, null)
                ), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        OperationObserver obsB = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String auth, List<BatchWatchTarget> targets, long waitMs) {
                routeBObsCalls.incrementAndGet();
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("batch-id-");
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir,
            cfg,
            obsA,
            route -> "routeB".equals(route.name()) ? obsB : obsA,
            new CompletionWaker(env, JSON, noop),
            inbox,
            env,
            clock,
            fs,
            exec,
            JSON
        ).orElseThrow()) {
            daemon.store().registerWatch("routeA", "claude-code", CLAUDE_SESSION, id1, "k1-0123456789abcdef", "srv");
            daemon.store().registerWatch("routeA", "claude-code", CLAUDE_SESSION, id2, "k2-0123456789abcdef", "srv");
            daemon.store().registerWatch("routeB", "claude-code", CLAUDE_SESSION, "3".repeat(48), "k3-0123456789abcdef", "srv");

            daemon.pollOnce(10L);

            assertThat(routeAObsCalls.get()).isGreaterThanOrEqualTo(1);
            assertThat(routeBObsCalls.get()).isGreaterThanOrEqualTo(1);
            List<DaemonStateStore.NoticeEntry> notices = daemon.store().listPending("claude-code", CLAUDE_SESSION, 0L);
            assertThat(notices).hasSize(1);
            assertThat(notices.getFirst().requestId()).isEqualTo(id2);
            assertThat(notices.getFirst().outcome()).isEqualTo("FAILED");
            assertThat(notices.getFirst().exitCode()).isEqualTo(2);
            assertThat(daemon.store().activeWatches()).extracting(DaemonStateStore.WatchEntry::requestId)
                .containsExactlyInAnyOrder(id1, "3".repeat(48));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0480")
    @Test
    @DisplayName("ResidentDaemon blocks control-char route tokens, releases Codex wake leases on executor rejection, and daemon entrypoints reject UNC paths")
    void rejectsControlCharTokensReleasesLeaseOnExecutorRejectionAndBlocksUnc(@TempDir Path dir) throws Exception {
        // 1. UNC paths rejected upfront at DaemonIpcClient, DaemonStateStore, and DaemonIpcServer without OS I/O
        SafeFilesystem fs = new SafeFilesystem();
        for (Path bad : List.of(
            Path.of("\\\\127.0.0.1\\share\\state"),
            io.github.jaeseongs95.opermand.client.TestClientFsLinks.syntheticPath("//127.0.0.1/share/state"),
            Path.of("\\/127.0.0.1/share/state")
        )) {
            assertThatThrownBy(() -> new DaemonIpcClient(bad, JSON, fs)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> DaemonStateStore.tryOpen(bad, JSON, Clock.systemUTC(), fs)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> {
                try (DaemonIpcServer unexpected = new DaemonIpcServer(bad, JSON, fs, Runnable::run, _ -> Map.of("ok", true))) {
                    throw new AssertionError("Expected constructor failure, opened " + unexpected.endpointFile());
                }
            }).isInstanceOf(IllegalArgumentException.class);
        }

        // 2. Route token containing CR/LF never reaches observer
        Path stateDir = dir.resolve("bad-tok-state");
        Path badTokFile = Files.writeString(dir.resolve("bad.tok"), "SECRET_DAEMON_TOK_999\r\nX-Evil: 1", StandardCharsets.UTF_8);
        WatchRouteConfig routeCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", badTokFile.toString(), null, null, List.of(), List.of())
        ), null);
        AtomicInteger observerCalls = new AtomicInteger();
        OperationObserver failIfCalled = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String authHeader, String id, long waitMs) {
                observerCalls.incrementAndGet();
                throw new AssertionError("Observer must not be called with invalid token");
            }
            @Override
            public ObservedOperation observeByKey(URI origin, String authHeader, String key, long waitMs) {
                observerCalls.incrementAndGet();
                throw new AssertionError("Observer must not be called with invalid token");
            }
            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                observerCalls.incrementAndGet();
                throw new AssertionError("Observer must not be called with invalid token");
            }
        };
        StandardEnvironment isolatedEnv = new StandardEnvironment();
        isolatedEnv.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        isolatedEnv.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool()) {
            try (ResidentDaemon daemon = ResidentDaemon.tryStart(
                stateDir, routeCfg, failIfCalled,
                new CompletionWaker(isolatedEnv, JSON, new CommandRunner() {
                    @Override public CommandResult run(List<String> cmd) { return new CommandResult(0, "", ""); }
                    @Override public long spawnDetached(List<String> cmd, Path wd) { return 1L; }
                }),
                null, isolatedEnv, Clock.systemUTC(), fs, pool::execute, JSON
            ).orElseThrow()) {
                daemon.store().registerWatch("prod", "codex", "s1", "a".repeat(48), null, "t1");
                daemon.pollOnce(10L);
                assertThat(observerCalls.get()).isZero();
            } finally {
                pool.shutdownNow();
            }
        }

        // 3. RejectedExecutionException during drainPendingCodexWakes immediately releases wake lease for fast retry
        Path rejectDir = dir.resolve("reject-lease-state");
        AtomicBoolean rejectWakes = new AtomicBoolean(false);
        AtomicInteger rejectedCount = new AtomicInteger(0);
        AtomicInteger executedCount = new AtomicInteger(0);
        try (java.util.concurrent.ExecutorService backing = java.util.concurrent.Executors.newCachedThreadPool()) {
            org.springframework.core.task.TaskExecutor flakyExecutor = task -> {
                if (rejectWakes.get()) {
                    rejectedCount.incrementAndGet();
                    throw new java.util.concurrent.RejectedExecutionException("saturated");
                }
                executedCount.incrementAndGet();
                backing.execute(task);
            };
            java.util.concurrent.atomic.AtomicReference<Instant> clockRef =
                new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T02:00:00Z"));
            Clock mutableClock = new Clock() {
                @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(java.time.ZoneId zone) { return this; }
                @Override public Instant instant() { return clockRef.get(); }
            };
            try (ResidentDaemon daemon = ResidentDaemon.tryStart(
                rejectDir, new WatchRouteConfig(List.of(), null), failIfCalled,
                new CompletionWaker(isolatedEnv, JSON, new CommandRunner() {
                    @Override public CommandResult run(List<String> cmd) { return new CommandResult(0, "", ""); }
                    @Override public long spawnDetached(List<String> cmd, Path wd) { return 1L; }
                }),
                null, isolatedEnv, mutableClock, fs, flakyExecutor, JSON
            ).orElseThrow()) {
                rejectWakes.set(true);
                int executedBefore = executedCount.get();
                daemon.store().recordTerminalNotice("prod", "codex", "sess-rej", "b".repeat(48), null, "t1", "COMPLETED", 0);
                daemon.drainPendingCodexWakes();
                awaitCondition(() -> rejectedCount.get() >= 1
                    && daemon.store().listPending("codex", "sess-rej", 0L).stream()
                        .anyMatch(n -> "EXECUTOR_REJECTED".equals(n.wakeReason())));
                assertThat(executedCount.get()).isEqualTo(executedBefore);
                // Advance only 2 seconds (well below 30s CODEX_LEASE_MS): released lease must be retried immediately once executor recovers
                rejectWakes.set(false);
                clockRef.set(clockRef.get().plusSeconds(2));
                daemon.drainPendingCodexWakes();
                awaitCondition(() -> executedCount.get() > executedBefore);
            } finally {
                rejectWakes.set(false);
                backing.shutdownNow();
            }
        }
    }

    private static AntigravitySidecarRelay createCorruptingRelay(
        Path customIpcDir,
        StandardEnvironment env,
        SafeFilesystem fs
    ) {
        DaemonIpcClient customClient = new DaemonIpcClient(customIpcDir, JSON, fs);
        CommandRunner corruptingRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                // Corrupt daemon.endpoint mid-wake so release_wake throws JacksonException (added as suppressed!)
                fs.writeAtomicFsync(customIpcDir.resolve("daemon.endpoint"), "{corrupt-json");
                throw new LinkageError("Primary wake error");
            }

            @Override
            public long spawnDetached(List<String> command, Path workDir) {
                return 0L;
            }
        };
        return new AntigravitySidecarRelay(customClient, new CompletionWaker(env, JSON, corruptingRunner), null);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        awaitCondition(condition, 3_000L);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                throw new AssertionError("Condition not met within " + timeoutMs + "ms");
            }
            LockSupport.parkNanos(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(15L)));
            if (Thread.interrupted()) {
                throw new InterruptedException("Interrupted while waiting for condition");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0481")
    @Test
    @DisplayName("ResidentDaemon applies per-route backoff on 302 auth, transient, missing-token, unknown-route, and legacy errors without starving healthy routes")
    void perRouteBackoffPreventsHotSpinAndIsolatesHealthyRoutes(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("backoff-state");
        Path goodTok = Files.writeString(dir.resolve("good.tok"), "good-route-token-01", StandardCharsets.UTF_8);
        Path authTok = Files.writeString(dir.resolve("auth.tok"), "auth-route-token-01", StandardCharsets.UTF_8);
        Path missingTok = dir.resolve("missing.tok");
        Path watchCfg = Files.writeString(dir.resolve("routes.json"), """
            {
              "routes": [
                { "name": "authfail", "origin": "https://auth.example.test", "tokenFile": "%s" },
                { "name": "flaky", "origin": "https://flaky.example.test", "tokenFile": "%s" },
                { "name": "notok", "origin": "https://notok.example.test", "tokenFile": "%s" },
                { "name": "legacy", "origin": "https://legacy.example.test", "tokenFile": "%s" },
                { "name": "healthy", "origin": "https://healthy.example.test", "tokenFile": "%s" }
              ]
            }
            """.formatted(
            authTok.toString().replace("\\", "\\\\"),
            goodTok.toString().replace("\\", "\\\\"),
            missingTok.toString().replace("\\", "\\\\"),
            goodTok.toString().replace("\\", "\\\\"),
            goodTok.toString().replace("\\", "\\\\")
        ), StandardCharsets.UTF_8);

        java.util.concurrent.atomic.AtomicReference<Instant> nowRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-23T12:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        java.util.concurrent.atomic.AtomicInteger authCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger flakyCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean flakyRecover = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger legacyCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger healthyCalls = new java.util.concurrent.atomic.AtomicInteger();

        OperationObserver observer = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String auth, List<BatchWatchTarget> targets, long waitMs) {
                if ("auth.example.test".equals(origin.getHost())) {
                    authCalls.incrementAndGet();
                    throw new OperationObserveException(302, "CLOUDFLARE_ACCESS_AUTH_REQUIRED", true, "302 redirect");
                }
                if ("flaky.example.test".equals(origin.getHost())) {
                    flakyCalls.incrementAndGet();
                    if (!flakyRecover.get()) {
                        throw new OperationObserveException(503, "SERVICE_UNAVAILABLE", true, "503 down");
                    }
                    return new BatchWatchResult(true, List.of(), true);
                }
                if ("legacy.example.test".equals(origin.getHost())) {
                    return new BatchWatchResult(false, List.of(), false);
                }
                if ("healthy.example.test".equals(origin.getHost())) {
                    healthyCalls.incrementAndGet();
                    return new BatchWatchResult(true, List.of(), true);
                }
                throw new AssertionError("Unexpected host: " + origin);
            }

            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                legacyCalls.incrementAndGet();
                throw new OperationObserveException(502, "BAD_GATEWAY", true, "legacy 502");
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                return observeById(origin, auth, key, waitMs);
            }
        };

        SafeFilesystem fs = new SafeFilesystem();
        WatchRouteConfig routeConfig = WatchRouteConfig.load(watchCfg, JSON);
        StandardEnvironment env = envOf(Map.of());
        java.util.concurrent.CountDownLatch loopGate = new java.util.concurrent.CountDownLatch(1);
        org.springframework.core.task.TaskExecutor gatedExec = createGatedVirtualExecutor("rd-backoff-", loopGate);
        CommandRunner noopRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                return new CommandResult(0, "", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                return -1L;
            }
        };

        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, routeConfig, observer, new CompletionWaker(env, JSON, noopRunner),
            null, env, mutableClock, fs, gatedExec, JSON
        ).orElseThrow()) {
            try {
                // 1. All-failing routes return positive sleep delay instead of 0ms spin.
                daemon.store().registerWatch("authfail", "claude-code", CLAUDE_SESSION, "a".repeat(48), null, "srv");
                daemon.store().registerWatch("flaky", "claude-code", CLAUDE_SESSION, "b".repeat(48), null, "srv");
                daemon.store().registerWatch("notok", "claude-code", CLAUDE_SESSION, "c".repeat(48), null, "srv");
                daemon.store().registerWatch("legacy", "claude-code", CLAUDE_SESSION, "d".repeat(48), null, "srv");
                daemon.store().registerWatch("unknown", "claude-code", CLAUDE_SESSION, "e".repeat(48), null, "srv");

                long firstDelay = daemon.pollOnceWithNextDelayMs(10L);
                assertThat(firstDelay).isEqualTo(1_000L);
                assertThat(authCalls.get()).isEqualTo(1);
                assertThat(flakyCalls.get()).isEqualTo(1);
                assertThat(legacyCalls.get()).isEqualTo(1);

                // Immediate re-poll skips all backed-off routes.
                long skippedDelay = daemon.pollOnceWithNextDelayMs(10L);
                assertThat(skippedDelay).isEqualTo(1_000L);
                assertThat(authCalls.get()).isEqualTo(1);
                assertThat(flakyCalls.get()).isEqualTo(1);
                assertThat(legacyCalls.get()).isEqualTo(1);

                // Advance 1s: flaky & legacy retry (backoff doubles to 2s); authfail stays skipped (30s window).
                nowRef.set(nowRef.get().plusSeconds(1L));
                long secondDelay = daemon.pollOnceWithNextDelayMs(10L);
                assertThat(secondDelay).isEqualTo(2_000L);
                assertThat(authCalls.get()).isEqualTo(1);
                assertThat(flakyCalls.get()).isEqualTo(2);
                assertThat(legacyCalls.get()).isEqualTo(2);

                // Advance 30s (total 31s): authfail retries and escalates to 60s; flaky recovers and clears backoff.
                flakyRecover.set(true);
                nowRef.set(nowRef.get().plusSeconds(30L));
                assertThat(daemon.pollOnceWithNextDelayMs(10L)).isZero();
                assertThat(authCalls.get()).isEqualTo(2);
                assertThat(flakyCalls.get()).isEqualTo(3);

                // Advance 30s more (total 61s): authfail still in 60s backoff; healthy sibling route still polls cleanly.
                daemon.store().registerWatch("healthy", "claude-code", CLAUDE_SESSION, "f".repeat(48), null, "srv");
                nowRef.set(nowRef.get().plusSeconds(30L));
                assertThat(daemon.pollOnceWithNextDelayMs(10L)).isZero();
                assertThat(authCalls.get()).isEqualTo(2);
                assertThat(healthyCalls.get()).isEqualTo(1);

                // Advance 30s more (total 91s): authfail retries after 60s escalation.
                nowRef.set(nowRef.get().plusSeconds(30L));
                assertThat(daemon.pollOnceWithNextDelayMs(10L)).isZero();
                assertThat(authCalls.get()).isEqualTo(3);
                assertThat(healthyCalls.get()).isEqualTo(2);
            } finally {
                loopGate.countDown();
            }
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

    private static org.springframework.core.task.TaskExecutor createGatedVirtualExecutor(
        String threadNamePrefix,
        java.util.concurrent.CountDownLatch loopGate
    ) {
        org.springframework.core.task.SimpleAsyncTaskExecutor baseExec = new org.springframework.core.task.SimpleAsyncTaskExecutor(threadNamePrefix);
        baseExec.setVirtualThreads(true);
        return task -> baseExec.execute(() -> {
            try {
                // Keep background watchLoop and IPC tasks off the caller thread; park until test assertions complete.
                boolean released = loopGate.await(5, TimeUnit.SECONDS);
                if (!released) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            task.run();
        });
    }
}
