package io.github.jaeseongs95.opermand.client.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.daemon.DaemonIpcClient;
import io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("CLI")
class ClientCommandBoundaryTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-CLI-0068")
    @Test
    @DisplayName("CLI entrypoint handles null args, blank host, -h help, null-host http origin, broken token stdin, and route token boundaries")
    void cliEntrypointOriginAndRouteTokenBoundaries(@TempDir Path tempDir) throws Exception {
        StandardEnvironment emptyEnv = envOf(Map.of());

        // Null args and blank --host print usage and exit 1; -h prints usage and exits 0.
        CliResult nullArgs = runWith(emptyEnv, InputStream.nullInputStream(), noopObserver(), noopRunner(), (String[]) null);
        assertThat(nullArgs.exitCode()).isEqualTo(1);
        assertThat(nullArgs.out()).contains("Usage: opermand-client");

        CliResult blankHost = runWith(emptyEnv, InputStream.nullInputStream(), noopObserver(), noopRunner(), "--host", "   ");
        assertThat(blankHost.exitCode()).isEqualTo(1);
        assertThat(blankHost.out()).contains("Usage: opermand-client");

        CliResult shortHelp = runWith(emptyEnv, InputStream.nullInputStream(), noopObserver(), noopRunner(), "-h");
        assertThat(shortHelp.exitCode()).isZero();
        assertThat(shortHelp.out()).contains("Usage: opermand-client");

        // http origin with null host hits isLoopbackHost(null) -> rejected with exit 1.
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        CliResult noHostHttp = runWith(emptyEnv, InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http:///no-host");
        assertThat(noHostHttp.exitCode()).isEqualTo(1);
        assertThat(noHostHttp.err()).contains("INVALID_REQUEST");

        // Broken InputStream on --token-stdin returns exit 1 with JSON error.
        Path sampleFile = Files.writeString(tempDir.resolve("payload.txt"), "hello", StandardCharsets.UTF_8);
        InputStream failingStdin = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("stdin-io-broken");
            }
        };
        CliResult brokenTokenStdin = runWith(emptyEnv, failingStdin, noopObserver(), noopRunner(),
            "upload", "--origin", "https://approve.example.test", "--token-stdin",
            "--file", sampleFile.toString(), "--operation-key", "op-key-1234567890");
        assertThat(brokenTokenStdin.exitCode()).isEqualTo(1);
        assertThat(brokenTokenStdin.err()).contains("Failed reading token from stdin");

        // Doctor evaluates routes with oversized tokenFile, empty tokenFile, no-token fallback, and PORTAL_CLOUDFLARED env.
        Path oversizedTok = Files.writeString(tempDir.resolve("huge.tok"), "z".repeat(SafeFilesystem.MAX_TOKEN_FILE_BYTES + 1), StandardCharsets.UTF_8);
        Path emptyTok = Files.writeString(tempDir.resolve("empty.tok"), "   \n", StandardCharsets.UTF_8);
        Path fakeCf = Files.writeString(tempDir.resolve("cloudflared"), "bin", StandardCharsets.UTF_8);
        Path watchCfg = Files.writeString(tempDir.resolve("doctor-routes.json"), """
            {
              "routes": [
                {"name": "oversized", "origin": "https://over.example.test", "tokenFile": "%s"},
                {"name": "empty-tok", "origin": "https://empty.example.test", "tokenFile": "%s"},
                {"name": "no-global", "origin": "https://noglob.example.test"}
              ]
            }
            """.formatted(escapeJson(oversizedTok), escapeJson(emptyTok)), StandardCharsets.UTF_8);

        StandardEnvironment cfEnv = envOf(Map.of(
            "OPERMAND_WATCH_CONFIG", watchCfg.toString(),
            "PORTAL_CLOUDFLARED", fakeCf.toString()
        ));
        CliResult doc = runWith(cfEnv, InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "doctor", "--inbox", inboxFile.toString());
        assertThat(doc.exitCode()).isZero();
        JsonNode docJson = JSON.readTree(doc.out());
        assertThat(docJson.path("cloudflaredConfigured").asBoolean()).isTrue();
        assertThat(docJson.path("routes")).hasSize(3);
        assertThat(docJson.path("routes").get(0).path("tokenConfigured").asBoolean()).isFalse();
        assertThat(docJson.path("routes").get(1).path("tokenConfigured").asBoolean()).isFalse();
        assertThat(docJson.path("routes").get(2).path("tokenConfigured").asBoolean()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0069")
    @Test
    @DisplayName("Foreground daemon subcommand starts with default and configured watch routes, serves IPC status, and exits 0 on IPC shutdown")
    void foregroundDaemonSubcommandStartAndShutdownLifecycle(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();

        // 1. Six-arg public constructor (customOperationObserver=false) with watch-config + default cloudflared + shutdown via IPC.
        Path stateDir1 = dir.resolve("fg-daemon-1");
        Path inbox1 = stateDir1.resolve("inbox.jsonl");
        Path fakeCf = Files.writeString(dir.resolve("cloudflared-bin"), "bin", StandardCharsets.UTF_8);
        Path watchCfg = Files.writeString(dir.resolve("fg-watch.json"), """
            {
              "cloudflared": "%s",
              "routes": [
                {"name": "prod", "origin": "https://prod.example.test", "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN"}
              ]
            }
            """.formatted(escapeJson(fakeCf)), StandardCharsets.UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        try (ClientCommand fgCmd1 = new ClientCommand(
            envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok-1")),
            JSON,
            FIXED_CLOCK,
            new PrintStream(out1, true, StandardCharsets.UTF_8),
            new PrintStream(err1, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ); ExecutorService daemonExec = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Integer> exit1 = CompletableFuture.supplyAsync(() -> fgCmd1.run(new String[] {
                "daemon", "--state-dir", stateDir1.toString(), "--inbox", inbox1.toString(), "--watch-config", watchCfg.toString()
            }), daemonExec);

            DaemonIpcClient ipc1 = new DaemonIpcClient(stateDir1, JSON, fs);
            try {
                JsonNode liveStatus = awaitDaemonStatus(ipc1);
                assertThat(liveStatus.path("ok").asBoolean()).isTrue();
            } finally {
                ipc1.send("shutdown", Map.of());
                assertThat(exit1.get(5, TimeUnit.SECONDS)).isZero();
            }
        }

        JsonNode startedJson = JSON.readTree(out1.toString(StandardCharsets.UTF_8));
        assertThat(startedJson.path("ok").asBoolean()).isTrue();
        assertThat(startedJson.path("started").asBoolean()).isTrue();
        assertThat(startedJson.path("transport").asString()).isIn("unix", "loopback");

        // 2. Foreground daemon without --watch-config (empty WatchRouteConfig) via custom observer constructor.
        Path stateDir2 = dir.resolve("fg-daemon-2");
        Path inbox2 = stateDir2.resolve("inbox.jsonl");
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        ClientCommand fgCmd2 = new ClientCommand(
            envOf(Map.of()),
            JSON,
            FIXED_CLOCK,
            new PrintStream(out2, true, StandardCharsets.UTF_8),
            new PrintStream(err2, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(),
            stubUploadTransport(),
            noopObserver(),
            new Sha256Digester(),
            noopRunner(),
            _ -> {}
        );
        try (ExecutorService daemonExec = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Integer> exit2 = CompletableFuture.supplyAsync(() -> fgCmd2.run(new String[] {
                "daemon", "--state-dir", stateDir2.toString(), "--inbox", inbox2.toString()
            }), daemonExec);

            DaemonIpcClient ipc2 = new DaemonIpcClient(stateDir2, JSON, fs);
            try {
                assertThat(awaitDaemonStatus(ipc2).path("ok").asBoolean()).isTrue();
            } finally {
                ipc2.send("shutdown", Map.of());
                assertThat(exit2.get(5, TimeUnit.SECONDS)).isZero();
            }
        }
        assertThat(out2.toString(StandardCharsets.UTF_8)).contains("\"started\":true");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0070")
    @Test
    @DisplayName("Foreground daemon resolves default, per-route cloudflared override, and custom OperationObserver on live registered watches")
    void foregroundDaemonRoutesWatchObserversForDefaultOverrideAndCustomObserver(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        String reqDefaultId = "a".repeat(48);
        String reqOverrideId = "b".repeat(48);
        String reqCustomId = "c".repeat(48);

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/operations/watch", ex -> {
            byte[] reqBytes = ex.getRequestBody().readAllBytes();
            JsonNode reqJson = JSON.readTree(new String(reqBytes, StandardCharsets.UTF_8));
            List<Map<String, Object>> outItems = new ArrayList<>();
            for (JsonNode item : reqJson.path("items")) {
                String id = item.path("id").asString("");
                Map<String, Object> op = Map.of(
                    "id", id,
                    "targetId", "srv-loop",
                    "state", "COMPLETED",
                    "failed", false,
                    "exitCode", 0
                );
                outItems.add(Map.of(
                    "id", id,
                    "status", "CHANGED",
                    "version", 2,
                    "operation", op
                ));
            }
            byte[] respBytes = JSON.writeValueAsString(Map.of(
                "ok", true,
                "data", Map.of("timedOut", false, "items", outItems)
            )).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, respBytes.length);
            try (java.io.OutputStream os = ex.getResponseBody()) {
                os.write(respBytes);
            }
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            Path fakeCfDefault = Files.writeString(dir.resolve("cf-default"), "bin", StandardCharsets.UTF_8);
            Path fakeCfOverride = Files.writeString(dir.resolve("cf-override"), "bin", StandardCharsets.UTF_8);
            Path watchCfg = Files.writeString(dir.resolve("route-observers.json"), """
                {
                  "cloudflared": "%s",
                  "routes": [
                    {"name": "default-cf", "origin": "%s", "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN"},
                    {"name": "override-cf", "origin": "%s", "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN", "cloudflared": "%s"}
                  ]
                }
                """.formatted(escapeJson(fakeCfDefault), origin, origin, escapeJson(fakeCfOverride)), StandardCharsets.UTF_8);

            // 1. Default 6-arg constructor (customOperationObserver=false) resolves defaultObserver and per-route override observer
            Path stateDir1 = dir.resolve("obs-daemon-1");
            Path inbox1 = stateDir1.resolve("inbox.jsonl");
            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            ByteArrayOutputStream err1 = new ByteArrayOutputStream();
            try (ClientCommand cmd1 = new ClientCommand(
                envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok-1")),
                JSON,
                FIXED_CLOCK,
                new PrintStream(out1, true, StandardCharsets.UTF_8),
                new PrintStream(err1, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ); ExecutorService daemonExec = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<Integer> exit1 = CompletableFuture.supplyAsync(() -> cmd1.run(new String[] {
                    "daemon", "--state-dir", stateDir1.toString(), "--inbox", inbox1.toString(), "--watch-config", watchCfg.toString()
                }), daemonExec);
                DaemonIpcClient ipc1 = new DaemonIpcClient(stateDir1, JSON, fs);
                try {
                    assertThat(awaitDaemonStatus(ipc1).path("ok").asBoolean()).isTrue();
                    assertThat(ipc1.send("register_watch", Map.of(
                        "routeName", "default-cf", "host", "codex", "sessionId", "s-obs", "requestId", reqDefaultId
                    )).orElseThrow().path("ok").asBoolean()).isTrue();
                    assertThat(ipc1.send("register_watch", Map.of(
                        "routeName", "override-cf", "host", "codex", "sessionId", "s-obs", "requestId", reqOverrideId
                    )).orElseThrow().path("ok").asBoolean()).isTrue();

                    JsonNode pending1 = awaitPendingCount(ipc1, "s-obs", 2);
                    assertThat(pending1.path("pending")).hasSize(2);
                } finally {
                    ipc1.send("shutdown", Map.of());
                }
                assertThat(exit1.get(5, TimeUnit.SECONDS)).isZero();
            }

            // 2. Custom observer constructor (customOperationObserver=true) routes directly to injected OperationObserver
            Path stateDir2 = dir.resolve("obs-daemon-2");
            Path inbox2 = stateDir2.resolve("inbox.jsonl");
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            ByteArrayOutputStream err2 = new ByteArrayOutputStream();
            OperationObserver customObserver = new OperationObserver() {
                @Override
                public ObservedOperation observeById(URI o, String a, String id, long w) {
                    return new ObservedOperation(id, null, "srv-custom", "COMPLETED", false, null, 0, false);
                }

                @Override
                public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                    throw new AssertionError();
                }
            };
            ClientCommand cmd2 = new ClientCommand(
                envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok-2")),
                JSON,
                FIXED_CLOCK,
                new PrintStream(out2, true, StandardCharsets.UTF_8),
                new PrintStream(err2, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(),
                stubUploadTransport(),
                customObserver,
                new Sha256Digester(),
                noopRunner(),
                _ -> {}
            );
            try (ExecutorService daemonExec = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<Integer> exit2 = CompletableFuture.supplyAsync(() -> cmd2.run(new String[] {
                    "daemon", "--state-dir", stateDir2.toString(), "--inbox", inbox2.toString(), "--watch-config", watchCfg.toString()
                }), daemonExec);
                DaemonIpcClient ipc2 = new DaemonIpcClient(stateDir2, JSON, fs);
                try {
                    assertThat(awaitDaemonStatus(ipc2).path("ok").asBoolean()).isTrue();
                    assertThat(ipc2.send("register_watch", Map.of(
                        "routeName", "default-cf", "host", "codex", "sessionId", "s-custom", "requestId", reqCustomId
                    )).orElseThrow().path("ok").asBoolean()).isTrue();

                    JsonNode pending2 = awaitPendingCount(ipc2, "s-custom", 1);
                    assertThat(pending2.path("pending")).hasSize(1);
                    assertThat(pending2.path("pending").get(0).path("requestId").asString()).isEqualTo(reqCustomId);
                } finally {
                    ipc2.send("shutdown", Map.of());
                }
                assertThat(exit2.get(5, TimeUnit.SECONDS)).isZero();
            }
        } finally {
            server.stop(0);
        }
    }

    private static JsonNode awaitPendingCount(DaemonIpcClient ipc, String sessionId, int expectedCount) throws InterruptedException {
        return pollUntilDeadline(
            TimeUnit.SECONDS.toNanos(5L),
            25L,
            () -> {
                Optional<JsonNode> reply = ipc.send("list_pending", Map.of("host", "codex", "sessionId", sessionId, "afterSeq", 0L));
                return reply.isPresent() && reply.orElseThrow().path("pending").size() >= expectedCount ? reply.orElseThrow() : null;
            },
            "Timed out waiting for " + expectedCount + " pending completion notice(s)"
        );
    }

    private static <T> T pollUntilDeadline(
        long timeoutNanos,
        long pollIntervalMs,
        java.util.function.Supplier<T> probe,
        String timeoutMessage
    ) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutNanos;
        while (true) {
            T result = probe.get();
            if (result != null) {
                return result;
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0L) {
                throw new AssertionError(timeoutMessage);
            }
            boolean signaled = new CountDownLatch(1).await(Math.min(pollIntervalMs, remainingMs), TimeUnit.MILLISECONDS);
            assertThat(signaled).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0071")
    @Test
    @DisplayName("Hook mode handles whitespace/non-object stdin, event formatting, Stop guards, control-char sanitization, invalid watch-config, and SessionStart cloudflared autostart")
    void hookStdinEventFormattingSanitizationAndSessionStartBoundaries(@TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("hook-inbox.jsonl");
        StandardEnvironment env = envOf(Map.of());

        // Whitespace-only stdin -> empty HookContext, exit 0; JSON array stdin -> exit 1.
        CliResult blankStdin = runWith(env, streamOf("   \n"), noopObserver(), noopRunner(),
            "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(blankStdin.exitCode()).isZero();
        assertThat(blankStdin.out()).isBlank();

        CliResult arrayStdin = runWith(env, streamOf("[1,2,3]"), noopObserver(), noopRunner(),
            "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(arrayStdin.exitCode()).isEqualTo(1);
        assertThat(arrayStdin.err()).contains("must be a JSON object");

        // Record two notices: one without target/operationKey and one with control characters in target.
        assertThat(runWith(env, InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-fmt",
            "--request-id", "a".repeat(48), "--receipt", "r-null-meta", "--claim", "c-null-meta"
        ).exitCode()).isZero();
        // CLI record rejects control characters in target fail-closed; sanitizer helper cleans raw strings.
        assertThat(runWith(env, InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-ctrl",
            "--request-id", "b".repeat(48), "--target", "srv\r\n\u0007\u007F1",
            "--receipt", "r-ctrl", "--claim", "c-ctrl"
        ).exitCode()).isNotZero();
        assertThat(ClientCommand.sanitizeSingleLine("srv\r\n\u0007\u007F1")).isEqualTo("srv    1");

        // Standard host output with event == null omits "event" key.
        CliResult noEventOut = runWith(env, streamOf("{\"session_id\":\"s-fmt\"}"), noopObserver(), noopRunner(),
            "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(noEventOut.exitCode()).isZero();
        JsonNode noEventJson = JSON.readTree(noEventOut.out());
        assertThat(noEventJson.has("event")).isFalse();
        assertThat(noEventJson.path("notices")).hasSize(1);

        // UserPromptSubmit and SessionStart emit hookSpecificOutput for validly recorded notices without control characters.
        CliResult promptOut = runWith(env, streamOf("{\"session_id\":\"s-fmt\",\"hook_event_name\":\"UserPromptSubmit\"}"),
            noopObserver(), noopRunner(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(promptOut.exitCode()).isZero();
        String addCtx = JSON.readTree(promptOut.out()).path("hookSpecificOutput").path("additionalContext").asString();
        assertThat(addCtx).contains("a".repeat(48)).doesNotContain("\r").doesNotContain("\u0007").doesNotContain("\u007F");

        CliResult sessionStartOut = runWith(env, streamOf("{\"session_id\":\"s-fmt\",\"hook_event_name\":\"SessionStart\"}"),
            noopObserver(), noopRunner(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(sessionStartOut.exitCode()).isZero();
        assertThat(sessionStartOut.out()).contains("\"hookEventName\":\"SessionStart\"");

        // Stop with stop_hook_active=true suppresses output; Stop with non-blocking flags emits decision=block.
        CliResult stopActive = runWith(env,
            streamOf("{\"session_id\":\"s-fmt\",\"hook_event_name\":\"Stop\",\"stop_hook_active\":true}"),
            noopObserver(), noopRunner(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(stopActive.exitCode()).isZero();
        assertThat(stopActive.out()).isBlank();

        CliResult stopAllowed = runWith(env,
            streamOf("{\"session_id\":\"s-fmt\",\"hook_event_name\":\"Stop\",\"stop_hook_active\":false,\"continuationActive\":\"not-bool\",\"fullyIdle\":true,\"terminationReason\":\"NORMAL\"}"),
            noopObserver(), noopRunner(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(stopAllowed.exitCode()).isZero();
        assertThat(stopAllowed.out()).contains("\"decision\":\"block\"");

        // Malformed --watch-config in PostToolUse emits WATCH_CONFIG_INVALID without failing the hook.
        Path badCfg = Files.writeString(dir.resolve("bad-watch.json"), "{corrupt", StandardCharsets.UTF_8);
        CliResult badCfgHook = runWith(env,
            streamOf("{\"session_id\":\"s-fmt\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\"}"),
            noopObserver(), noopRunner(), "--inbox", inboxFile.toString(), "--host", "codex", "--watch-config", badCfg.toString());
        assertThat(badCfgHook.exitCode()).isZero();
        assertThat(badCfgHook.err()).contains("WATCH_CONFIG_INVALID");

        // SessionStart via OPERMAND_WATCH_CONFIG + --cloudflared spawns detached daemon with --cloudflared argument.
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        Path fakeCf = Files.writeString(dir.resolve("cloudflared"), "bin", StandardCharsets.UTF_8);
        Path validCfg = Files.writeString(dir.resolve("valid-watch.json"),
            "{\"routes\":[{\"name\":\"prod\",\"origin\":\"https://prod.example.test\",\"tokenEnv\":\"OPERMAND_PROD_DEVICE_TOKEN\"}]}",
            StandardCharsets.UTF_8);
        List<List<String>> spawned = new ArrayList<>();
        CommandRunner recordingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                spawned.add(List.copyOf(command));
                return 1234L;
            }
        };
        StandardEnvironment startEnv = envOf(Map.of(
            "OPERMAND_WATCH_CONFIG", validCfg.toString(),
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));
        CliResult autoStart = runWith(startEnv, streamOf("{\"session_id\":\"s-auto\",\"hook_event_name\":\"SessionStart\"}"),
            noopObserver(), recordingRunner, "--inbox", inboxFile.toString(),
            "--state-dir", dir.resolve("autostart-state").toString(), "--cloudflared", fakeCf.toString(), "--host", "codex");
        assertThat(autoStart.exitCode()).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.getFirst()).contains("--cloudflared", fakeCf.toAbsolutePath().normalize().toString(), "daemon");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0072")
    @ParameterizedTest
    @ValueSource(strings = {"submit", "a-submit", "a:submit", "a.submit", "a/submit"})
    @DisplayName("PostToolUse recognizes all submit tool delimiter variants via stringified tool_input")
    void postToolUseRecognizesSubmitToolDelimiterVariants(String toolName, @TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("inbox.jsonl");
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok"
        ));
        List<List<String>> spawned = new ArrayList<>();
        CommandRunner spy = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                spawned.add(List.copyOf(command));
                return 9001L;
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preservedEnvKeys) {
                spawned.add(List.copyOf(command));
                return 9001L;
            }
        };

        String stdin = """
            {"session_id":"s-sub","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"ServerName":"opermand","ToolName":"%s","Arguments":"{\\"operationKey\\":\\"submit_variant_key_0001\\"}"}}
            """.formatted(toolName);
        CliResult res = runWith(env, streamOf(stdin), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(res.exitCode()).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.getFirst()).contains("--operation-key", "submit_variant_key_0001");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0073")
    @ParameterizedTest
    @ValueSource(strings = {"files", "a-files", "a:files", "a.files", "a/files"})
    @DisplayName("PostToolUse spawns watcher for files(action=move) across delimiter variants and ignores files(action=list)")
    void postToolUseFilesToolVariantsAndActions(String toolName, @TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("inbox.jsonl");
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok"
        ));
        List<List<String>> spawned = new ArrayList<>();
        CommandRunner spy = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                spawned.add(List.copyOf(command));
                return 9002L;
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preservedEnvKeys) {
                spawned.add(List.copyOf(command));
                return 9002L;
            }
        };

        // action=list must be ignored
        String listStdin = """
            {"session_id":"s-files","hook_event_name":"PostToolUse","toolCall":{"name":"call_mcp_tool","args":{"ServerName":"opermand","ToolName":"%s","Arguments":"{\\"action\\":\\"list\\",\\"operationKey\\":\\"files_list_ignored_0001\\"}"}}}
            """.formatted(toolName);
        assertThat(runWith(env, streamOf(listStdin), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "codex").exitCode()).isZero();
        assertThat(spawned).isEmpty();

        // action=move must spawn watcher
        String moveStdin = """
            {"session_id":"s-files","hook_event_name":"PostToolUse","toolCall":{"name":"call_mcp_tool","args":{"ServerName":"opermand","ToolName":"%s","Arguments":"{\\"action\\":\\"move\\",\\"operationKey\\":\\"files_move_spawned_0001\\"}"}}}
            """.formatted(toolName);
        assertThat(runWith(env, streamOf(moveStdin), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "codex").exitCode()).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.getFirst()).contains("--operation-key", "files_move_spawned_0001");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0074")
    @Test
    @DisplayName("PostToolUse handles malformed tool responses, blank tool names, missing JAR, and propagates route tokenFile/tokenEnv/cloudflared")
    void postToolUseMalformedEnvelopesMissingJarAndRouteArgs(@TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("inbox.jsonl");
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        Path fakeCf = Files.writeString(dir.resolve("cloudflared"), "bin", StandardCharsets.UTF_8);
        Path tokFile = Files.writeString(dir.resolve("route.tok"), "route-file-secret\n", StandardCharsets.UTF_8);
        Path watchCfg = Files.writeString(dir.resolve("spawn-routes.json"), """
            {
              "routes": [
                {"name": "file-route", "origin": "https://file.example.test", "tokenFile": "%s", "cloudflared": "%s", "servers": ["file_srv"]},
                {"name": "env-route", "origin": "https://env.example.test", "tokenEnv": "OPERMAND_STAGING_ROUTE_TOKEN", "servers": ["env_srv"]}
              ]
            }
            """.formatted(escapeJson(tokFile), escapeJson(fakeCf)), StandardCharsets.UTF_8);

        List<List<String>> spawned = new ArrayList<>();
        CommandRunner spy = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                spawned.add(List.copyOf(command));
                return 9003L;
            }
        };

        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok",
            "OPERMAND_STAGING_ROUTE_TOKEN", "env-route-secret"
        ));

        // Ignored payloads: non-object data, content array with non-text / blank / array / bad JSON, missing state, blank tool_name, non-object Arguments, invalid operationKey.
        List<String> ignoredPayloads = List.of(
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":\"not-object\"}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"content\":[{\"type\":\"image\",\"data\":\"x\"},{\"type\":\"text\",\"text\":\"   \"},{\"type\":\"text\",\"text\":\"[1,2]\"},{\"type\":\"text\",\"text\":\"{bad\"}]}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "a".repeat(48) + "\"}}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"   \",\"tool_input\":{\"operationKey\":\"blank_tool_ignored_0001\"}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"submit\",\"tool_input\":{\"Arguments\":[1,2]}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"submit\",\"tool_input\":{\"Arguments\":\"{bad\"}}",
            "{\"session_id\":\"s-bad\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"submit\",\"tool_input\":{\"operationKey\":\"short\"}}"
        );
        for (String payload : ignoredPayloads) {
            assertThat(runWith(env, streamOf(payload), noopObserver(), spy,
                "--inbox", inboxFile.toString(), "--host", "codex").exitCode()).isZero();
        }
        assertThat(spawned).isEmpty();

        // Null tool_name on claude-code with pending tool_response still spawns when JAR is present, and skips cleanly when JAR is absent.
        String nullToolPending = "{\"session_id\":\"s-null-tool\",\"hook_event_name\":\"PostToolUse\","
            + "\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "a".repeat(48) + "\",\"state\":\"pending\"}}}";
        StandardEnvironment noJarEnv = envOf(Map.of(
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok",
            "java.class.path", dir.resolve("classes").toString()
        ));
        assertThat(runWith(noJarEnv, streamOf(nullToolPending), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "claude-code").exitCode()).isZero();
        assertThat(spawned).isEmpty();

        StandardEnvironment missingJarEnv = envOf(Map.of(
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok",
            "java.class.path", dir.resolve("missing-client.jar").toString()
        ));
        assertThat(runWith(missingJarEnv, streamOf(nullToolPending), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "claude-code").exitCode()).isZero();
        assertThat(spawned).isEmpty();

        // Route with tokenFile + cloudflared propagates both flags to detached watcher.
        String fileRouteHook = """
            {"session_id":"s-route","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool",
             "tool_input":{"ServerName":"file_srv","ToolName":"submit","Arguments":{"operationKey":"file_route_spawn_key_01"}}}
            """;
        assertThat(runWith(env, streamOf(fileRouteHook), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--watch-config", watchCfg.toString()).exitCode()).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.getFirst()).contains("--token-file", tokFile.toAbsolutePath().normalize().toString(), "--cloudflared", fakeCf.toAbsolutePath().normalize().toString());

        // Route with tokenEnv propagates --token-env to detached watcher.
        String envRouteHook = """
            {"session_id":"s-route","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool",
             "tool_input":{"ServerName":"env_srv","ToolName":"submit","Arguments":{"operationKey":"env_route_spawn_key_02"}}}
            """;
        assertThat(runWith(env, streamOf(envRouteHook), noopObserver(), spy,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--watch-config", watchCfg.toString()).exitCode()).isZero();
        assertThat(spawned).hasSize(2);
        assertThat(spawned.get(1)).contains("--token-env", "OPERMAND_STAGING_ROUTE_TOKEN");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0075")
    @Test
    @org.junit.jupiter.api.Tag("fs-links")
    @DisplayName("resolveClientJarPath returns null without throwing when java.class.path points to a symlink JAR")
    void resolveClientJarPathReturnsNullWithoutThrowingForSymlinkJar(@TempDir Path dir) throws Exception {
        Path realJar = Files.writeString(dir.resolve("real-client.jar"), "jar-bytes");
        Path symlinkJar = Files.createSymbolicLink(dir.resolve("link-client.jar"), realJar);
        try {
            StandardEnvironment symlinkEnv = envOf(Map.of("java.class.path", symlinkJar.toString()));
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            try (ClientCommand cmd = new ClientCommand(
                symlinkEnv,
                JSON,
                FIXED_CLOCK,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                streamOf(""),
                stubUploadTransport(),
                noopObserver(),
                new Sha256Digester(),
                noopRunner(),
                _ -> {}
            )) {
                assertThat(cmd.resolveClientJarPath()).isNull();
                assertThat(ClientCommand.validateRegularJarCandidate(realJar)).isEqualTo(realJar.toAbsolutePath().normalize());
            }
        } finally {
            Files.deleteIfExists(symlinkJar);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0076")
    @Test
    @DisplayName("ClientCommand handles corrupt wait cursors, malformed daemon pending arrays, server/local watch outcomes, and autostart directory/env boundaries")
    void waitCursorMalformedDaemonPendingWatchOutcomesAndAutostartBoundaries(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        Path stateDir = dir.resolve("ipc-cursor-state");
        Path inboxFile = stateDir.resolve("inbox.jsonl");
        String hash = new Sha256Digester().digestUtf8("claude-code|s-cur").hex().substring(0, 24);
        Path cursorFile = stateDir.resolve("waiters").resolve("cursor-" + hash + ".seq");
        Files.createDirectories(cursorFile.getParent());

        AtomicInteger waitCall = new AtomicInteger();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("cli-cur-");
        exec.setVirtualThreads(true);
        try (exec;
             DaemonIpcServer mockServer = new DaemonIpcServer(stateDir, JSON, fs, exec, req -> {
            if ("wait_next".equals(req.path("command").asString(""))) {
                int c = waitCall.incrementAndGet();
                if (c == 1) {
                    return Map.of("ok", true, "currentSeq", 0L, "pending", "not-an-array");
                }
                return Map.of("ok", true, "currentSeq", 2L, "pending", List.of(
                    "skip-non-object",
                    Map.ofEntries(
                        Map.entry("seq", 2L),
                        Map.entry("receipt", "11111111-1111-4111-8111-111111111111"),
                        Map.entry("claim", "22222222-2222-4222-8222-222222222222"),
                        Map.entry("host", "claude-code"),
                        Map.entry("sessionId", "s-cur"),
                        Map.entry("requestId", "d".repeat(48)),
                        Map.entry("outcome", "COMPLETED"),
                        Map.entry("exitCode", 0),
                        Map.entry("terminal", true),
                        Map.entry("createdAt", "2026-12-06T10:00:00Z")
                    )
                ));
            }
            return Map.of("ok", true);
        })) {
            assertThat(mockServer.endpointFile()).isRegularFile();

            // 1. Blank cursor file -> treated as 0; non-array pending -> empty notice list, exit 0.
            Files.writeString(cursorFile, "   \n", StandardCharsets.UTF_8);
            CliResult res1 = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
                "--host", "claude-code", "--session", "s-cur", "--wait", "--wait-timeout-ms", "0",
                "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString());
            assertThat(res1.exitCode()).isZero();

            // 2. Non-numeric cursor file -> treated as 0; non-object element skipped and valid notice delivered (exit 2).
            Files.writeString(cursorFile, "corrupt-seq", StandardCharsets.UTF_8);
            CliResult res2 = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
                "--host", "claude-code", "--session", "s-cur", "--wait", "--wait-timeout-ms", "0",
                "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString());
            assertThat(res2.exitCode()).isEqualTo(2);
            assertThat(res2.err()).contains("d".repeat(48));

            // 2b. Invalid UTF-8 cursor file -> strict UTF-8 read failure treated as 0 and notice still delivered (exit 2).
            Files.write(cursorFile, new byte[] {(byte) 0xFF, (byte) 0xFE});
            CliResult res2b = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
                "--host", "claude-code", "--session", "s-cur", "--wait", "--wait-timeout-ms", "0",
                "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString());
            assertThat(res2b.exitCode()).isEqualTo(2);
            assertThat(res2b.err()).contains("d".repeat(48));

            // 3. Cursor file occupied by directory -> writeWaitCursor emits WAIT_CURSOR_WRITE_FAILED without aborting exit 2.
            Files.deleteIfExists(cursorFile);
            Files.createDirectory(cursorFile);
            CliResult res3 = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
                "--host", "claude-code", "--session", "s-cur", "--wait", "--wait-timeout-ms", "0",
                "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString());
            assertThat(res3.exitCode()).isEqualTo(2);
            assertThat(res3.err()).contains("WAIT_CURSOR_WRITE_FAILED");
        }

        // Server watch mode: TIMEOUT -> exit 0 (no wake field); non-retryable ERROR -> exit 1; route global fallback & route tokenEnv.
        Path watchInbox = dir.resolve("watch-outcomes.jsonl");
        OperationObserver timeoutObserver = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                return new ObservedOperation(id, null, "srv", "RUNNING", null, null, null, true);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        StandardEnvironment watchEnv = envOf(Map.of(
            "OPERMAND_DEVICE_TOKEN", "global-dev-tok",
            "OPERMAND_STAGING_ROUTE_TOKEN", "route-env-secret"
        ));
        CliResult timedOut = runWith(watchEnv, InputStream.nullInputStream(), timeoutObserver, noopRunner(),
            "watch", "a".repeat(48), "--host", "codex", "--session", "s-to",
            "--origin", "https://portal.example.test", "--inbox", watchInbox.toString(), "--wait-timeout-ms", "0");
        assertThat(timedOut.exitCode()).isZero();
        JsonNode toJson = JSON.readTree(timedOut.out());
        assertThat(toJson.path("reachedTerminal").asBoolean()).isFalse();
        assertThat(toJson.path("stopReason").asString()).isEqualTo("TIMEOUT");
        assertThat(toJson.path("lastState").asString()).isEqualTo("RUNNING");
        assertThat(toJson.has("wake")).isFalse();

        OperationObserver fatalObserver = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                throw new OperationObserveException(401, "UNAUTHORIZED", false, "invalid token");
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        CliResult errored = runWith(watchEnv, InputStream.nullInputStream(), fatalObserver, noopRunner(),
            "watch", "b".repeat(48), "--host", "codex", "--session", "s-err",
            "--origin", "https://portal.example.test", "--inbox", watchInbox.toString(), "--wait-timeout-ms", "100");
        assertThat(errored.exitCode()).isEqualTo(1);
        assertThat(JSON.readTree(errored.out()).path("stopReason").asString()).isEqualTo("UNAUTHORIZED");

        // watch --route with global fallback (no tokenFile/tokenEnv on route) and with route tokenEnv.
        Path routesFile = Files.writeString(dir.resolve("watch-routes.json"), """
            {
              "routes": [
                {"name": "global-fb", "origin": "https://fb.example.test"},
                {"name": "env-only", "origin": "https://env.example.test", "tokenEnv": "OPERMAND_STAGING_ROUTE_TOKEN"}
              ]
            }
            """, StandardCharsets.UTF_8);
        OperationObserver terminalObs = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                return new ObservedOperation(id, null, "srv", "COMPLETED", false, null, 0, false);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        CliResult fbWatch = runWith(watchEnv, InputStream.nullInputStream(), terminalObs, noopRunner(),
            "watch", "c".repeat(48), "--host", "claude-code", "--session", "s-fb",
            "--watch-config", routesFile.toString(), "--route", "global-fb", "--inbox", watchInbox.toString());
        assertThat(fbWatch.exitCode()).isZero();
        assertThat(JSON.readTree(fbWatch.out()).path("reachedTerminal").asBoolean()).isTrue();

        CliResult envWatch = runWith(watchEnv, InputStream.nullInputStream(), terminalObs, noopRunner(),
            "watch", "d".repeat(48), "--host", "claude-code", "--session", "s-env",
            "--watch-config", routesFile.toString(), "--route", "env-only", "--inbox", watchInbox.toString());
        assertThat(envWatch.exitCode()).isZero();
        assertThat(JSON.readTree(envWatch.out()).path("reachedTerminal").asBoolean()).isTrue();

        // Local synthetic watch with --notify-hook, --exit-code, and --wait.
        CliResult localWait = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "watch", "e".repeat(48), "--host", "codex", "--session", "s-local",
            "--inbox", watchInbox.toString(), "--notify-hook", "--exit-code", "7", "--wait", "--wait-timeout-ms", "50");
        assertThat(localWait.exitCode()).isZero();
        assertThat(localWait.out()).contains("\"pendingCount\":1", "\"exitCode\":7");

        // Autostart boundaries: missing action, directory as executable, and empty env home/workdir fallback.
        assertThat(runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "autostart").exitCode()).isEqualTo(1);

        Path dirAsExe = Files.createDirectory(dir.resolve("dir-as-exe"));
        CliResult dirExeRes = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "autostart", "register", "--platform", "linux", "--executable", dirAsExe.toString());
        assertThat(dirExeRes.exitCode()).isEqualTo(1);
        assertThat(dirExeRes.err()).contains("regular file");

        Path validBin = Files.writeString(dir.resolve("opermand-bin"), "bin", StandardCharsets.UTF_8);
        CliResult bareEnvAuto = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "autostart", "register", "--platform", "linux", "--executable", validBin.toString());
        assertThat(bareEnvAuto.exitCode()).isZero();
        assertThat(bareEnvAuto.out()).contains("\"registered\":true");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0077")
    @Test
    @DisplayName("Validates PostToolUse watcher guards, JAR candidate safety, daemon preserved env keys, strict boolean parsing, and unknown flags")
    void postToolUseGuardsJarValidationPreservedEnvKeysAndFlagParsing(@TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("guards-inbox.jsonl");
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        List<List<String>> spawnedCmds = new ArrayList<>();
        List<java.util.Set<String>> spawnedEnvKeys = new ArrayList<>();
        CommandRunner capturingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                return spawnDetached(command, workingDirectory, java.util.Set.of());
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preservedEnvKeys) {
                spawnedCmds.add(List.copyOf(command));
                spawnedEnvKeys.add(java.util.Set.copyOf(preservedEnvKeys));
                return 4321L;
            }
        };
        StandardEnvironment env = envOf(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok"
        ));

        // 1. Non-Claude host PostToolUse with unrelated tool_name and pending-looking tool_response must NOT spawn watcher
        String unrelatedPending = "{\"session_id\":\"s-unrel\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"unrelated_tool\","
            + "\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "e".repeat(48) + "\",\"state\":\"pending\"}}}";
        assertThat(runWith(env, streamOf(unrelatedPending), noopObserver(), capturingRunner,
            "--inbox", inboxFile.toString(), "--host", "codex").exitCode()).isZero();
        assertThat(spawnedCmds).isEmpty();

        // 2. PostToolUse with --wait suppresses background watcher spawn even for a matching submit tool
        String matchingPending = "{\"session_id\":\"s-wait\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\","
            + "\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "f".repeat(48) + "\",\"state\":\"pending\"}}}";
        assertThat(runWith(env, streamOf(matchingPending), noopObserver(), capturingRunner,
            "--inbox", inboxFile.toString(), "--host", "codex", "--wait", "--wait-timeout-ms", "0").exitCode()).isZero();
        assertThat(spawnedCmds).isEmpty();

        // 3. validateRegularJarCandidate returns null without throwing for unsafe traversal, UNC, and directory paths
        assertThat(ClientCommand.validateRegularJarCandidate(Path.of("a", "..", "evil.jar"))).isNull();
        assertThat(ClientCommand.validateRegularJarCandidate(
            io.github.jaeseongs95.opermand.client.TestClientFsLinks.syntheticPath("\\\\host\\share\\client.jar")
        )).isNull();
        assertThat(ClientCommand.validateRegularJarCandidate(dir)).isNull();
        assertThat(ClientCommand.validateRegularJarCandidate(fakeJar)).isEqualTo(fakeJar.toAbsolutePath().normalize());

        // 4. SessionStart daemon autostart with route having NO tokenEnv passes default preserved env keys only
        Path noTokenEnvCfg = Files.writeString(dir.resolve("no-token-env.json"),
            "{\"routes\":[{\"name\":\"plain\",\"origin\":\"https://plain.example.test\"}]}",
            StandardCharsets.UTF_8);
        StandardEnvironment plainStartEnv = envOf(Map.of(
            "OPERMAND_WATCH_CONFIG", noTokenEnvCfg.toString(),
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));
        CliResult plainStart = runWith(plainStartEnv, streamOf("{\"session_id\":\"s-plain\",\"hook_event_name\":\"SessionStart\"}"),
            noopObserver(), capturingRunner, "--inbox", inboxFile.toString(),
            "--state-dir", dir.resolve("state-plain").toString(), "--host", "codex");
        assertThat(plainStart.exitCode()).isZero();
        assertThat(spawnedEnvKeys).hasSize(1);
        assertThat(spawnedEnvKeys.getFirst()).containsExactlyInAnyOrder(
            "OPERMAND_DEVICE_TOKEN", "BRIDGE_DEVICE_TOKEN", "CF_ACCESS_CLIENT_SECRET"
        );

        // Route with explicit tokenEnv merges it into preserved daemon env keys
        Path withTokenEnvCfg = Files.writeString(dir.resolve("with-token-env.json"),
            "{\"routes\":[{\"name\":\"custom\",\"origin\":\"https://custom.example.test\",\"tokenEnv\":\"OPERMAND_PROD_ROUTE_TOKEN\"}]}",
            StandardCharsets.UTF_8);
        StandardEnvironment customStartEnv = envOf(Map.of(
            "OPERMAND_WATCH_CONFIG", withTokenEnvCfg.toString(),
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));
        CliResult customStart = runWith(customStartEnv, streamOf("{\"session_id\":\"s-custom\",\"hook_event_name\":\"SessionStart\"}"),
            noopObserver(), capturingRunner, "--inbox", inboxFile.toString(),
            "--state-dir", dir.resolve("state-custom").toString(), "--host", "codex");
        assertThat(customStart.exitCode()).isZero();
        assertThat(spawnedEnvKeys).hasSize(2);
        assertThat(spawnedEnvKeys.get(1)).contains("OPERMAND_PROD_ROUTE_TOKEN", "OPERMAND_DEVICE_TOKEN");

        // 5. --terminal accepts false strictly, rejects invalid boolean text, and unknown --flag=secret omits secret from error
        CliResult falseTerm = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-bool",
            "--request-id", "a".repeat(48), "--receipt", "r-false", "--claim", "c-false", "--terminal", "false");
        assertThat(falseTerm.exitCode()).isZero();
        assertThat(JSON.readTree(falseTerm.out()).path("terminal").asBoolean()).isFalse();

        CliResult badTerm = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-bool",
            "--request-id", "a".repeat(48), "--terminal", "not-a-bool");
        assertThat(badTerm.exitCode()).isEqualTo(1);
        assertThat(badTerm.err()).contains("Invalid boolean value for --terminal");

        CliResult unknownWithEq = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "doctor", "--unknown-secret-flag=SENSITIVE_VALUE_99");
        assertThat(unknownWithEq.exitCode()).isEqualTo(1);
        assertThat(unknownWithEq.err())
            .contains("Unknown flag: --unknown-secret-flag")
            .doesNotContain("SENSITIVE_VALUE_99");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0078")
    @Test
    @DisplayName("SessionStart daemon autostart falls back to default env keys on corrupt watch config, TerminalOperationStates rejects unknown outcomes, and HttpUploadTransport blocks restricted headers")
    void sessionStartCorruptWatchConfigTerminalStateAndRestrictedUploadHeader(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("corrupt-cfg-state");
        Path inbox = stateDir.resolve("inbox.jsonl");
        Path corruptWatchCfg = Files.writeString(dir.resolve("corrupt-watch.json"), "{not-json", StandardCharsets.UTF_8);
        Path fakeJar = Files.writeString(dir.resolve("opermand-client.jar"), "jar", StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicReference<java.util.Set<String>> capturedKeys = new java.util.concurrent.atomic.AtomicReference<>();
        CommandRunner capturingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 1L; }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preserveEnvKeys) {
                capturedKeys.set(preserveEnvKeys);
                return 42L;
            }
        };
        CliResult res = runWith(
            envOf(Map.of(
                "OPERMAND_CLIENT_JAR", fakeJar.toString(),
                "OPERMAND_WATCH_CONFIG", corruptWatchCfg.toString()
            )),
            streamOf("{\"hook_event_name\":\"SessionStart\",\"session_id\":\"s-corrupt\"}"),
            noopObserver(),
            capturingRunner,
            "--host", "codex",
            "--state-dir", stateDir.toString(),
            "--inbox", inbox.toString()
        );
        assertThat(res.exitCode()).isZero();
        assertThat(capturedKeys.get()).isNull();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> io.github.jaeseongs95.opermand.client.TerminalOperationStates.requireTerminalState("BOGUS_STATE"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported terminal outcome: BOGUS_STATE");

        try (java.net.http.HttpClient httpClient = java.net.http.HttpClient.newHttpClient()) {
            io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport transport =
                new io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport(
                    httpClient,
                    JSON,
                    _ -> Map.of("Connection", "keep-alive-secret-val")
                );
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> transport.begin(
                URI.create("http://127.0.0.1:1"),
                "Bearer valid-token-123",
                new RequestKey("rk-restricted-hdr"),
                new FileName("sample.txt"),
                5L,
                new Digest("a".repeat(64))
            ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid HTTP header: Connection")
                .hasMessageNotContaining("keep-alive-secret-val");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0079")
    @Test
    @DisplayName("Sanitizes all writeError paths, rejects NUL-wrapped tokens, prevents LD_PRELOAD tokenEnv injection, trims custom tokenEnv, and maps UncheckedIOException to IO_ERROR")
    void sanitizesErrorsBlocksNulTokensPreventsInjectionTrimsTokenEnvAndHandlesUncheckedIo(@TempDir Path dir) throws Exception {
        Path inboxFile = dir.resolve("sec-inbox.jsonl");
        Path fakeJar = Files.writeString(dir.resolve("opermand-client.jar"), "jar", StandardCharsets.UTF_8);
        Path validTokFile = Files.writeString(dir.resolve("valid.tok"), "valid-token-value\r\n", StandardCharsets.UTF_8);

        // 1. Sibling writeError path (WATCH_LAUNCH_FAILED) redacts Bearer/Authorization secrets from thrown exception message
        CommandRunner secretThrowingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new IllegalStateException("spawn failed: Authorization: Bearer SECRET_WATCH_LEAK_662");
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preserveEnvKeys) {
                throw new IllegalStateException("spawn failed: Authorization: Bearer SECRET_WATCH_LEAK_662");
            }
        };
        String pendingHook = "{\"session_id\":\"s-sec\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\","
            + "\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "a".repeat(48) + "\",\"state\":\"pending\"}}}";
        CliResult watchFail = runWith(
            envOf(Map.of(
                "OPERMAND_CLIENT_JAR", fakeJar.toString(),
                "BRIDGE_ORIGIN", "https://portal.example.test",
                "OPERMAND_DEVICE_TOKEN", "dev-tok"
            )),
            streamOf(pendingHook),
            noopObserver(),
            secretThrowingRunner,
            "--host", "codex",
            "--inbox", inboxFile.toString()
        );
        assertThat(watchFail.exitCode()).isZero();
        assertThat(watchFail.err())
            .contains("\"error\":\"WATCH_LAUNCH_FAILED\"")
            .contains("Authentication or HTTP header validation failed")
            .doesNotContain("SECRET_WATCH_LEAK_662");

        // 2. Leading/trailing NUL, BEL, and ESC control characters in token file, stdin, or env are rejected without echoing token
        Path nulTokFile = Files.writeString(dir.resolve("nul-byte.tok"), "\u0000SUPER_SECRET_NUL_FILE\u0000\n", StandardCharsets.UTF_8);
        CliResult nulFileRes = runWith(
            envOf(Map.of()),
            InputStream.nullInputStream(),
            noopObserver(),
            noopRunner(),
            "status", "--origin", "https://portal.example.test", "--token-file", nulTokFile.toString(),
            "--uuid", "12345678-1234-4234-8234-123456789abc"
        );
        assertThat(nulFileRes.exitCode()).isEqualTo(1);
        assertThat(nulFileRes.err())
            .contains("Authentication token contains invalid characters")
            .doesNotContain("SUPER_SECRET_NUL_FILE");

        CliResult nulEnvRes = runWith(
            envOf(Map.of("OPERMAND_DEVICE_TOKEN", "\u0007SUPER_SECRET_BEL_ENV\u001B")),
            InputStream.nullInputStream(),
            noopObserver(),
            noopRunner(),
            "status", "--origin", "https://portal.example.test",
            "--uuid", "12345678-1234-4234-8234-123456789abc"
        );
        assertThat(nulEnvRes.exitCode()).isEqualTo(1);
        assertThat(nulEnvRes.err())
            .contains("Authentication token contains invalid characters")
            .doesNotContain("SUPER_SECRET_BEL_ENV");

        // Malformed URI with embedded password in --origin never echoes password
        CliResult malformedOrigin = runWith(
            envOf(Map.of()),
            InputStream.nullInputStream(),
            noopObserver(),
            noopRunner(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "https://user:SECRET_BAD_URI_PASS@bad host"
        );
        assertThat(malformedOrigin.exitCode()).isEqualTo(1);
        assertThat(malformedOrigin.err())
            .contains("Origin is not a valid URI")
            .doesNotContain("SECRET_BAD_URI_PASS");

        // 3. --token-file + --token-env LD_PRELOAD never injects LD_PRELOAD into child watcher preservedEnv,
        //    padded --token-env is rejected strictly, and exact scoped --token-env is preserved into child watcher env
        List<java.util.Set<String>> capturedEnvSets = new ArrayList<>();
        CommandRunner envCapturingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                return spawnDetached(command, workingDirectory, java.util.Set.of());
            }
            @Override public long spawnDetached(List<String> command, Path workingDirectory, java.util.Set<String> preserveEnvKeys) {
                capturedEnvSets.add(java.util.Set.copyOf(preserveEnvKeys));
                return 9001L;
            }
        };
        CliResult ldPreloadAttempt = runWith(
            envOf(Map.of("OPERMAND_CLIENT_JAR", fakeJar.toString(), "BRIDGE_ORIGIN", "https://portal.example.test")),
            streamOf(pendingHook),
            noopObserver(),
            envCapturingRunner,
            "--host", "codex",
            "--inbox", inboxFile.toString(),
            "--token-file", validTokFile.toString(),
            "--token-env", "LD_PRELOAD"
        );
        assertThat(ldPreloadAttempt.exitCode()).isZero();
        assertThat(ldPreloadAttempt.err()).contains("WATCH_LAUNCH_FAILED").contains("Invalid --token-env variable name");
        assertThat(capturedEnvSets).isEmpty();

        // --token-file with valid unrelated --token-env does NOT forward unrelated tokenEnv to child watcher
        CliResult tokenFileWins = runWith(
            envOf(Map.of("OPERMAND_CLIENT_JAR", fakeJar.toString(), "BRIDGE_ORIGIN", "https://portal.example.test")),
            streamOf(pendingHook),
            noopObserver(),
            envCapturingRunner,
            "--host", "codex",
            "--inbox", dir.resolve("file-wins.jsonl").toString(),
            "--token-file", validTokFile.toString(),
            "--token-env", "OPERMAND_TEST_ROUTE_TOKEN"
        );
        assertThat(tokenFileWins.exitCode()).isZero();
        assertThat(capturedEnvSets).hasSize(1);
        assertThat(capturedEnvSets.getFirst()).doesNotContain("OPERMAND_TEST_ROUTE_TOKEN", "LD_PRELOAD");

        // Whitespace-padded --token-env is rejected; exact scoped --token-env is preserved into child watcher env
        CliResult paddedTokenEnv = runWith(
            envOf(Map.of(
                "OPERMAND_CLIENT_JAR", fakeJar.toString(),
                "BRIDGE_ORIGIN", "https://portal.example.test",
                "OPERMAND_DEV_DEVICE_TOKEN", "custom-tok-ok"
            )),
            streamOf(pendingHook),
            noopObserver(),
            envCapturingRunner,
            "--host", "codex",
            "--inbox", dir.resolve("padded-env.jsonl").toString(),
            "--token-env", " OPERMAND_DEV_DEVICE_TOKEN "
        );
        assertThat(paddedTokenEnv.exitCode()).isZero();
        assertThat(paddedTokenEnv.err()).contains("WATCH_LAUNCH_FAILED").contains("Invalid --token-env variable name");
        assertThat(capturedEnvSets).hasSize(1);

        CliResult exactTokenEnv = runWith(
            envOf(Map.of(
                "OPERMAND_CLIENT_JAR", fakeJar.toString(),
                "BRIDGE_ORIGIN", "https://portal.example.test",
                "OPERMAND_DEV_DEVICE_TOKEN", "custom-tok-ok"
            )),
            streamOf(pendingHook),
            noopObserver(),
            envCapturingRunner,
            "--host", "codex",
            "--inbox", dir.resolve("exact-env.jsonl").toString(),
            "--token-env", "OPERMAND_DEV_DEVICE_TOKEN"
        );
        assertThat(exactTokenEnv.exitCode()).isZero();
        assertThat(capturedEnvSets).hasSize(2);
        assertThat(capturedEnvSets.get(1)).contains("OPERMAND_DEV_DEVICE_TOKEN");

        // Direct buildPreservedDaemonEnvKeys validation: rejects padded/unsafe/forbidden keys while keeping allowed exact keys
        List<String> forbiddenTokenEnvs = List.of(
            "OPERMAND_MASTERKEY_ROUTE_TOKEN",
            "OPERMAND_CUSTOM_ROUTE_TOKEN",
            "LD_PRELOAD",
            "JAVA_TOOL_OPTIONS",
            "BRIDGE_ADMIN_TOKEN",
            "BRIDGE_UI_TICKET_KEY",
            "BRIDGE_OIDC_CLIENT_SECRET",
            "ANTIGRAVITY_CSRF_TOKEN",
            "CLASSPATH",
            "OPENSSL_CONF",
            "SHELLOPTS",
            "GLIBC_TUNABLES",
            "GCONV_PATH",
            "PS4",
            "NODE_PATH",
            "DOTNET_STARTUP_HOOKS",
            "PATH",
            "HOME",
            "USER",
            "USERPROFILE",
            "SYSTEMROOT",
            "XDG_RUNTIME_DIR",
            "DBUS_SESSION_BUS_ADDRESS",
            "BRIDGE_ORIGIN",
            "CF_ACCESS_CLIENT_ID",
            "CF_ACCESS_CLIENT_SECRET"
        );
        List<String> mixedExtra = new ArrayList<>();
        mixedExtra.add(null);
        mixedExtra.add("   ");
        mixedExtra.add("bad-name");
        mixedExtra.add("BAD KEY");
        mixedExtra.add("KEY\nINJECT");
        mixedExtra.add("KEY\0NUL");
        mixedExtra.addAll(forbiddenTokenEnvs);
        mixedExtra.add(" OPERMAND_EXTRA_ROUTE_TOKEN ");
        mixedExtra.add("OPERMAND_PROD_ROUTE_TOKEN");
        mixedExtra.add("OPERMAND_CUSTOM_ROUTE_TOKEN");
        mixedExtra.add("OPERMAND_MASTERKEY_ROUTE_TOKEN");
        java.util.Set<String> built = ClientCommand.buildPreservedDaemonEnvKeys(mixedExtra);
        assertThat(built)
            .contains("OPERMAND_PROD_ROUTE_TOKEN", "OPERMAND_DEVICE_TOKEN", "BRIDGE_DEVICE_TOKEN", "CF_ACCESS_CLIENT_SECRET")
            .doesNotContain(
                " OPERMAND_EXTRA_ROUTE_TOKEN ", "OPERMAND_EXTRA_ROUTE_TOKEN",
                "OPERMAND_MASTERKEY_ROUTE_TOKEN", "OPERMAND_CUSTOM_ROUTE_TOKEN",
                "LD_PRELOAD", "JAVA_TOOL_OPTIONS", "BRIDGE_ADMIN_TOKEN", "BRIDGE_UI_TICKET_KEY",
                "BRIDGE_OIDC_CLIENT_SECRET", "ANTIGRAVITY_CSRF_TOKEN", "CLASSPATH", "OPENSSL_CONF",
                "SHELLOPTS", "GLIBC_TUNABLES", "GCONV_PATH", "PS4", "NODE_PATH", "DOTNET_STARTUP_HOOKS",
                "PATH", "HOME", "USER", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "bad-name", "BAD KEY"
            );
        assertThat(ClientCommand.buildPreservedDaemonEnvKeys(null))
            .containsExactlyInAnyOrder("OPERMAND_DEVICE_TOKEN", "BRIDGE_DEVICE_TOKEN", "CF_ACCESS_CLIENT_SECRET");
        assertThat(ClientCommand.sanitizeSingleLine("alpha\u0085beta\n\u007Fgamma")).isEqualTo("alpha beta  gamma");

        // All forbidden tokenEnv names are rejected identically by ClientCommand, CLI --token-env, and WatchRouteConfig
        for (String forbiddenEnv : forbiddenTokenEnvs) {
            assertThat(ClientCommand.isForbiddenTokenEnvKey(forbiddenEnv))
                .as("ClientCommand.isForbiddenTokenEnvKey(%s)", forbiddenEnv).isTrue();
            CliResult cliRejected = runWith(
                envOf(Map.of(forbiddenEnv, "sensitive-value-must-not-be-sent")),
                InputStream.nullInputStream(),
                noopObserver(),
                noopRunner(),
                "status", "--origin", "https://portal.example.test",
                "--token-env", forbiddenEnv,
                "--uuid", "12345678-1234-4234-8234-123456789abc"
            );
            assertThat(cliRejected.exitCode()).as("CLI --token-env %s exit", forbiddenEnv).isEqualTo(1);
            assertThat(cliRejected.err()).contains("Invalid --token-env variable name");

            Path badRouteCfg = Files.writeString(
                dir.resolve("bad-route-" + forbiddenEnv + ".json"),
                "{\"routes\":[{\"name\":\"bad\",\"origin\":\"https://prod.example.test\",\"tokenEnv\":\"" + forbiddenEnv + "\"}]}",
                StandardCharsets.UTF_8
            );
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig.load(badRouteCfg, JSON)
            ).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv name");
        }

        // 4. UncheckedIOException during command execution is caught by ClientCommand.run() and emits sanitized IO_ERROR JSON
        UploadTransport ioFailingTransport = new UploadTransport() {
            @Override public ArtifactUuid begin(URI origin, String auth, RequestKey key, FileName name, long size, Digest sha256) {
                throw new java.io.UncheckedIOException("disk error Bearer SECRET_UIO_LEAK", new IOException("io"));
            }
            @Override public ChunkAck putChunk(URI origin, String auth, ArtifactUuid uuid, int seq, byte[] bytes, Digest chunkSha256) {
                throw new AssertionError();
            }
            @Override public ArtifactUuid complete(URI origin, String auth, ArtifactUuid uuid) {
                throw new AssertionError();
            }
            @Override public StagedStatus stat(URI origin, String auth, ArtifactUuid uuid) {
                throw new java.io.UncheckedIOException("stat failed Bearer SECRET_UIO_LEAK", new IOException("io"));
            }
        };
        ByteArrayOutputStream uioOut = new ByteArrayOutputStream();
        ByteArrayOutputStream uioErr = new ByteArrayOutputStream();
        ClientCommand uioCmd = new ClientCommand(
            envOf(Map.of("OPERMAND_DEVICE_TOKEN", "valid-tok")),
            JSON,
            FIXED_CLOCK,
            new PrintStream(uioOut, true, StandardCharsets.UTF_8),
            new PrintStream(uioErr, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(),
            ioFailingTransport,
            noopObserver(),
            new Sha256Digester(),
            noopRunner(),
            _ -> {}
        );
        int uioExit = uioCmd.run(new String[]{
            "status", "--origin", "https://portal.example.test", "--uuid", "12345678-1234-4234-8234-123456789abc"
        });
        assertThat(uioExit).isEqualTo(1);
        assertThat(uioErr.toString(StandardCharsets.UTF_8))
            .contains("\"error\":\"IO_ERROR\"")
            .contains("Authentication or HTTP header validation failed")
            .doesNotContain("SECRET_UIO_LEAK");

        // 5. --receipt with --origin and token stays in server watch mode (never forced synthetic local)
        String srvOpId = "a".repeat(48);
        AtomicInteger srvPolls = new AtomicInteger();
        OperationObserver serverModeObs = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                srvPolls.incrementAndGet();
                return new ObservedOperation(id, null, "srv", "COMPLETED", false, null, 0, false);
            }
            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                throw new AssertionError();
            }
        };
        CliResult serverReceiptWatch = runWith(
            envOf(Map.of("OPERMAND_DEVICE_TOKEN", "dev-tok")),
            InputStream.nullInputStream(),
            serverModeObs,
            noopRunner(),
            "watch", srvOpId,
            "--origin", "https://portal.example.test",
            "--receipt", "rcpt-srv-1",
            "--host", "claude-code",
            "--session", "s-rcpt",
            "--inbox", dir.resolve("srv-rcpt.jsonl").toString()
        );
        assertThat(serverReceiptWatch.exitCode()).isZero();
        assertThat(srvPolls.get()).isEqualTo(1);
        assertThat(serverReceiptWatch.out()).contains("\"mode\":\"server\"", "\"reachedTerminal\":true");

        // 6. invalid UTF-8 and oversized stdin are rejected fail-closed
        CliResult badUtf8Hook = runWith(
            envOf(Map.of()),
            new ByteArrayInputStream(new byte[]{(byte) 0xFF, (byte) 0xFE}),
            noopObserver(),
            noopRunner(),
            "--inbox", inboxFile.toString(),
            "--host", "codex"
        );
        assertThat(badUtf8Hook.exitCode()).isEqualTo(1);

        byte[] oversizedStdin = new byte[1_048_576 + 16];
        java.util.Arrays.fill(oversizedStdin, (byte) ' ');
        CliResult hugeStdinHook = runWith(
            envOf(Map.of()),
            new ByteArrayInputStream(oversizedStdin),
            noopObserver(),
            noopRunner(),
            "--inbox", inboxFile.toString(),
            "--host", "codex"
        );
        assertThat(hugeStdinHook.exitCode()).isEqualTo(1);
    }

    private static JsonNode awaitDaemonStatus(DaemonIpcClient ipc) throws InterruptedException {
        return pollUntilDeadline(
            TimeUnit.SECONDS.toNanos(5L),
            20L,
            () -> {
                Optional<JsonNode> status = ipc.send("status", Map.of());
                return status.isPresent() && status.orElseThrow().path("ok").asBoolean(false) ? status.orElseThrow() : null;
            },
            "Timed out waiting for foreground daemon IPC status"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0080")
    @Test
    @DisplayName("Rejects extended Windows device prefix paths before Path.of normalization across inbox, jar, and java.home resolution")
    void rejectsExtendedDevicePrefixBeforePathOf(@TempDir Path dir) throws Exception {
        Path fakeJar = Files.writeString(dir.resolve("client.jar"), "jar", StandardCharsets.UTF_8);
        Path fakeJavaBin = Files.createDirectories(dir.resolve("jdk").resolve("bin"));
        Files.writeString(fakeJavaBin.resolve("java.exe"), "bin", StandardCharsets.UTF_8);
        Files.writeString(fakeJavaBin.resolve("java"), "bin", StandardCharsets.UTF_8);

        String extendedJar = "\\\\?\\" + fakeJar.toAbsolutePath();
        assertThat(ClientCommand.validateRegularJarCandidate(extendedJar)).isNull();

        String extendedDir = "\\\\?\\" + dir.toAbsolutePath();
        for (String envKey : List.of("LOCALAPPDATA", "XDG_STATE_HOME", "HOME")) {
            CliResult res = runWith(
                envOf(Map.of(envKey, extendedDir)),
                InputStream.nullInputStream(),
                noopObserver(),
                noopRunner(),
                "doctor"
            );
            assertThat(res.exitCode()).as("doctor with %s=%s", envKey, extendedDir).isEqualTo(1);
            assertThat(res.err()).as("doctor stderr for %s", envKey).contains("INVALID_REQUEST");
        }

        String extendedJavaHome = "\\\\?\\" + dir.resolve("jdk").toAbsolutePath();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ClientCommand cmd = new ClientCommand(
            envOf(Map.of("java.home", extendedJavaHome, "java.class.path", extendedJar)),
            JSON,
            FIXED_CLOCK,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(),
            stubUploadTransport(),
            noopObserver(),
            new Sha256Digester(),
            noopRunner(),
            _ -> {}
        );
        assertThat(cmd.resolveJavaExecutable(null)).isNull();
        assertThat(cmd.resolveClientJarPath()).isNull();
    }

    private static CliResult runWith(
        Environment env,
        InputStream in,
        OperationObserver observer,
        CommandRunner runner,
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
            stubUploadTransport(),
            observer,
            new Sha256Digester(),
            runner,
            _ -> {}
        );
        int code = cmd.run(args);
        return new CliResult(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private static InputStream streamOf(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String escapeJson(Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    private static StandardEnvironment envOf(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }

    private static CommandRunner noopRunner() {
        return new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 1L; }
        };
    }

    private static OperationObserver noopObserver() {
        return new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
    }

    private static UploadTransport stubUploadTransport() {
        ArtifactUuid fixedUuid = ArtifactUuid.parse("12345678-1234-4234-8234-123456789abc");
        return new UploadTransport() {
            @Override public ArtifactUuid begin(URI origin, String auth, RequestKey key, FileName name, long size, Digest sha256) { return fixedUuid; }
            @Override public ChunkAck putChunk(URI origin, String auth, ArtifactUuid uuid, int seq, byte[] bytes, Digest chunkSha256) { return new ChunkAck(uuid, 1, bytes.length); }
            @Override public ArtifactUuid complete(URI origin, String auth, ArtifactUuid uuid) { return uuid; }
            @Override public StagedStatus stat(URI origin, String auth, ArtifactUuid uuid) { return new StagedStatus(uuid, "READY", 0L, 0L, null); }
        };
    }

    private record CliResult(int exitCode, String out, String err) {
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0118")
    @Test
    @DisplayName("Raw CLI options and sibling value parsers reject control/NUL/CRLF/outer-whitespace padding instead of trimming")
    void rawOptionsAndSiblingParsersRejectTrimBypass(@TempDir Path tempDir) throws Exception {
        // CLI options
        Path okFile = tempDir.resolve("ok.txt");
        CliResult badOrigin = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "upload", "--origin", "\0https://example.test\r\n ", "--file", okFile.toString(), "--operation-key", "op_key_0123456789");
        assertThat(badOrigin.exitCode()).isNotZero();
        CliResult badStateDir = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "doctor", "--state-dir", "\0" + tempDir + "\r\n ");
        assertThat(badStateDir.exitCode()).isNotZero();
        CliResult badKey = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
            "upload", "--origin", "https://example.test", "--file", okFile.toString(), "--operation-key", " op_key_0123456789\n");
        assertThat(badKey.exitCode()).isNotZero();

        // Sibling parsers
        org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> io.github.jaeseongs95.opermand.client.TerminalOperationStates.parseState("\0completed\r\n"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(HookEvent.fromWire("\0PostToolUse\r\n")).isEmpty();
        assertThat(HookEvent.fromWire(" PostToolUse ")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.client.watch.WatchStopReason.fromWire("\0TERMINAL\r\n")).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.client.inbox.CompletionNotice(
            "rcpt", "claim", "codex", "\0sess-1\r\n", "req", "", "", "COMPLETED", 0, true, "2026-12-06T00:00:00Z", null
        )).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig.Route(
            "\0prod\r\n", "https://example.test", null, null, null, List.of(), List.of()
        )).isInstanceOf(IllegalArgumentException.class);
        try (io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore store =
                 io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.tryOpen(
                     tempDir.resolve("trim-store"), JSON, FIXED_CLOCK, new SafeFilesystem()).orElseThrow()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.registerWatch("\0prod\r\n", "codex", "sess-1", "a".repeat(48), null, "srv-1"))
                .isInstanceOf(IllegalArgumentException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.registerWatch("prod", "codex", "sess-1", "\0" + "a".repeat(48) + "\r\n", null, "srv-1"))
                .isInstanceOf(IllegalArgumentException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.registerWatch("prod", "codex", "sess-1", "a".repeat(48), null, "\0srv-1\r\n"))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0119")
    @Test
    @DisplayName("runAck fails immediately when running daemon returns ok:false without falling through to legacy inbox.ack")
    void runAckRefusesLegacyFallthroughOnDaemonRejection(@TempDir Path tempDir) throws Exception {
        Path stateDir = Files.createDirectories(tempDir.resolve("ack-state"));
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        io.github.jaeseongs95.opermand.client.inbox.CompletionInbox inbox =
            new io.github.jaeseongs95.opermand.client.inbox.CompletionInbox(inboxFile, JSON, FIXED_CLOCK);
        inbox.record(new io.github.jaeseongs95.opermand.client.inbox.CompletionNotice(
            "rcpt-1", "claim-1", "codex", "sess-1", "a".repeat(48), "", "srv-1", "COMPLETED", 0, true, "2026-12-06T00:00:00Z", null
        ));
        try (SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("ack-ipc-")) {
            exec.setVirtualThreads(true);
            try (DaemonIpcServer server = new DaemonIpcServer(
                     stateDir, JSON, new SafeFilesystem(), exec,
                     _ -> Map.of("ok", false, "error", "ACK_DENIED", "message", "daemon rejected ack"))) {
                assertThat(server.transport()).isNotBlank();
                CliResult res = runWith(envOf(Map.of()), InputStream.nullInputStream(), noopObserver(), noopRunner(),
                    "ack", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString(),
                    "--host", "codex", "--session", "sess-1", "--receipt", "rcpt-1", "--claim", "claim-1");
                assertThat(res.exitCode()).isNotZero();
                assertThat(res.err()).contains("daemon rejected ack");
                assertThat(inbox.listPending("codex", "sess-1"))
                    .extracting(io.github.jaeseongs95.opermand.client.inbox.CompletionNotice::receipt)
                    .containsExactly("rcpt-1");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0120")
    @Test
    @DisplayName("formatNoticeSummary sanitizes BiDi, ZWSP, line/paragraph separators, and supplementary plane FORMAT code points")
    void sanitizeAndFormatNoticeSummaryStripHiddenAndSupplementaryChars() {
        String dirty = "req\u202Eabc\u200Bdef\u2028ghi\u2029jkl\uDB40\uDC01end";
        String clean = ClientCommand.sanitizeSingleLine(dirty);
        assertThat(clean)
            .doesNotContain("\u202E")
            .doesNotContain("\u200B")
            .doesNotContain("\u2028")
            .doesNotContain("\u2029")
            .doesNotContain("\uDB40\uDC01")
            .contains("req")
            .contains("end");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0121")
    @Test
    @DisplayName("ClientCommand.runDaemon closes its SimpleAsyncTaskExecutor on already-running, normal shutdown, and startup-failure exits")
    void runDaemonClosesExecutorAndClientCommandIsAutoCloseable(@TempDir Path tempDir) throws Exception {
        // 1. alreadyRunning path -> closes executor cleanly
        Path stateDir1 = Files.createDirectories(tempDir.resolve("daemon-close-already-running"));
        Path inboxFile1 = tempDir.resolve("inbox1.jsonl");
        AtomicInteger closeCount1 = new AtomicInteger();
        try (io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore held =
                 io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.tryOpen(
                     stateDir1, JSON, FIXED_CLOCK, SafeFilesystem.INSTANCE).orElseThrow()) {
            assertThat(held.activeWatches()).isEmpty();
            try (ClientCommand cmd = new ClientCommand(
                envOf(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(new byte[0]),
                stubUploadTransport(), new Sha256Digester(), noopRunner(),
                () -> trackingDaemonExecutor(closeCount1, false)
            )) {
                int rc = cmd.run(new String[]{"daemon", "--state-dir", stateDir1.toString(), "--inbox", inboxFile1.toString()});
                assertThat(rc).isZero();
            }
        }
        assertThat(closeCount1.get()).as("alreadyRunning exit must close daemon executor").isEqualTo(1);

        // 2. Normal startup + IPC shutdown path -> finally closes executor (kills finally removal mutation)
        Path stateDir2 = Files.createDirectories(tempDir.resolve("daemon-close-normal"));
        Path inboxFile2 = tempDir.resolve("inbox2.jsonl");
        AtomicInteger closeCount2 = new AtomicInteger();
        try (ClientCommand cmd = new ClientCommand(
            envOf(Map.of()), JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(new byte[0]),
            stubUploadTransport(), new Sha256Digester(), noopRunner(),
            () -> trackingDaemonExecutor(closeCount2, false)
        ); ExecutorService runner = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Integer> exit = CompletableFuture.supplyAsync(() -> cmd.run(new String[]{
                "daemon", "--state-dir", stateDir2.toString(), "--inbox", inboxFile2.toString()
            }), runner);
            DaemonIpcClient ipc = new DaemonIpcClient(stateDir2, JSON, SafeFilesystem.INSTANCE);
            try {
                assertThat(awaitDaemonStatus(ipc).path("ok").asBoolean()).isTrue();
            } finally {
                ipc.send("shutdown", Map.of());
            }
            assertThat(exit.get(5, TimeUnit.SECONDS)).isZero();
        }
        assertThat(closeCount2.get()).as("normal shutdown exit must close daemon executor").isEqualTo(1);

        // 3. Startup exception path -> finally still closes executor (kills finally removal mutation)
        Path stateDir3 = Files.createDirectories(tempDir.resolve("daemon-close-throw"));
        Path inboxFile3 = tempDir.resolve("inbox3.jsonl");
        AtomicInteger closeCount3 = new AtomicInteger();
        try (ClientCommand cmd = new ClientCommand(
            envOf(Map.of()), JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(new byte[0]),
            stubUploadTransport(), new Sha256Digester(), noopRunner(),
            () -> trackingDaemonExecutor(closeCount3, true)
        )) {
            assertThatThrownBy(() -> cmd.run(new String[]{
                "daemon", "--state-dir", stateDir3.toString(), "--inbox", inboxFile3.toString()
            })).isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        }
        assertThat(closeCount3.get()).as("exception exit must still close daemon executor").isEqualTo(1);

        // 4. Control/whitespace-padded hook tool names fail closed and never spawn watcher
        Path watchCfg = Files.writeString(tempDir.resolve("watch-padded.json"), """
            {
              "version": 1,
              "routes": [
                {
                  "name": "prod",
                  "origin": "https://prod.example.test",
                  "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
                  "servers": ["prod"],
                  "tools": ["submit"]
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        AtomicInteger spawned = new AtomicInteger();
        CommandRunner countingRunner = new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workDir) {
                spawned.incrementAndGet();
                return 42L;
            }
        };
        String paddedHook = """
            {
              "hook_event_name": "PostToolUse",
              "session_id": "sess-1234",
              "tool_name": "\\u0000call_mcp_tool\\r\\n ",
              "tool_input": {
                "ServerName": "\\u0000prod\\r\\n ",
                "ToolName": "\\u0000submit\\r\\n ",
                "Arguments": {"operationKey": "op-padded-123456"}
              }
            }
            """;
        CliResult paddedRes = runWith(
            envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok-1")),
            streamOf(paddedHook),
            noopObserver(),
            countingRunner,
            "--host", "antigravity",
            "--inbox", tempDir.resolve("padded-inbox.jsonl").toString(),
            "--watch-config", watchCfg.toString()
        );
        assertThat(paddedRes.exitCode()).isZero();
        assertThat(spawned.get()).as("control/whitespace-padded hook tool names must fail closed without spawning watcher").isZero();
    }

    private static org.springframework.core.task.SimpleAsyncTaskExecutor trackingDaemonExecutor(
        AtomicInteger closeCount,
        boolean rejectExecute
    ) {
        org.springframework.core.task.SimpleAsyncTaskExecutor exec = new org.springframework.core.task.SimpleAsyncTaskExecutor("track-daemon-") {
            @Override
            public void execute(@org.jspecify.annotations.NonNull Runnable task) {
                if (rejectExecute) {
                    throw new java.util.concurrent.RejectedExecutionException("simulated-daemon-start-failure");
                }
                super.execute(task);
            }

            @Override
            public void close() {
                closeCount.incrementAndGet();
                super.close();
            }
        };
        exec.setVirtualThreads(true);
        return exec;
    }
}
