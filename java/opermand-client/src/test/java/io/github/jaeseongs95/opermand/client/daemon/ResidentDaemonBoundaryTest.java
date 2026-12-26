package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.watch.BatchWatchItemStatus;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class ResidentDaemonBoundaryTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SESSION_ID = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-06T09:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-INT-0482")
    @Test
    @DisplayName("ResidentDaemon handles null routeConfig, null routeObserverResolver, unknown persisted routes, and exposes transport()")
    void nullConfigNullResolverUnknownPersistedRouteAndTransport(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("null-cfg-state");
        StandardEnvironment env = envOf(Map.of("OPERMAND_DEVICE_TOKEN", "tok-1"));
        AtomicInteger observerCalls = new AtomicInteger();
        OperationObserver countingObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                observerCalls.incrementAndGet();
                return new ObservedOperation(id, null, "srv", "RUNNING", null, null, null, true);
            }
            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                observerCalls.incrementAndGet();
                return new ObservedOperation("a".repeat(48), k, "srv", "RUNNING", null, null, null, true);
            }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-null-");
        exec.setVirtualThreads(true);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, null, countingObserver, null,
            new CompletionWaker(env, JSON, noopRunner()), null, env, FIXED_CLOCK, fs, exec, JSON
        ).orElseThrow()) {
            assertThat(daemon.transport()).isIn("unix", "loopback");

            DaemonIpcClient ipc = new DaemonIpcClient(stateDir, JSON, fs);
            JsonNode rejected = ipc.send("register_watch", Map.of(
                "routeName", "default", "host", "codex", "sessionId", SESSION_ID, "requestId", "1".repeat(48)
            )).orElseThrow();
            assertThat(rejected.path("ok").asBoolean()).isFalse();
            assertThat(rejected.path("error").asString()).isEqualTo("INVALID_REQUEST");

            daemon.store().registerWatch("removed-route", "codex", SESSION_ID, "1".repeat(48), null, "srv");
            daemon.pollOnce(10L);
            assertThat(observerCalls.get()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0483")
    @Test
    @DisplayName("ResidentDaemon enforces route token isolation on blank/oversized files and falls back to default observer when resolver returns null")
    void routeTokenBoundariesAndNullObserverFallback(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("token-bounds-state");
        Path blankTokFile = Files.writeString(dir.resolve("blank.tok"), "   \n", StandardCharsets.UTF_8);
        Path oversizedTokFile = Files.writeString(dir.resolve("oversized.tok"), "x".repeat(SafeFilesystem.MAX_TOKEN_FILE_BYTES + 1), StandardCharsets.UTF_8);

        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("blank-sources", "https://blank.example.test", blankTokFile.toString(), "OPERMAND_TEST_ROUTE_TOKEN", null, List.of(), List.of()),
            new WatchRouteConfig.Route("oversized-file", "https://big.example.test", oversizedTokFile.toString(), null, null, List.of(), List.of()),
            new WatchRouteConfig.Route("no-global", "https://noglobal.example.test", null, null, null, List.of(), List.of())
        ), null);

        StandardEnvironment blankEnv = envOf(Map.of(
            "OPERMAND_TEST_ROUTE_TOKEN", "   ",
            "OPERMAND_DEVICE_TOKEN", "   ",
            "BRIDGE_DEVICE_TOKEN", "   "
        ));
        AtomicInteger calls = new AtomicInteger();
        OperationObserver obs = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                calls.incrementAndGet();
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-tok-");
        exec.setVirtualThreads(true);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, cfg, obs, _ -> null,
            new CompletionWaker(blankEnv, JSON, noopRunner()), null, blankEnv, FIXED_CLOCK, fs, exec, JSON
        ).orElseThrow()) {
            daemon.store().registerWatch("blank-sources", "codex", SESSION_ID, "1".repeat(48), null, "srv");
            daemon.store().registerWatch("oversized-file", "codex", SESSION_ID, "2".repeat(48), null, "srv");
            daemon.store().registerWatch("no-global", "codex", SESSION_ID, "3".repeat(48), null, "srv");
            daemon.pollOnce(10L);
            assertThat(calls.get()).isZero();
        }

        // Single route with neither OPERMAND_DEVICE_TOKEN nor BRIDGE_DEVICE_TOKEN present skips polling cleanly.
        Path absentTokDir = dir.resolve("absent-global-tok");
        WatchRouteConfig absentTokCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("no-env-route", "https://noenv.example.test", null, null, null, List.of(), List.of())
        ), null);
        StandardEnvironment emptyEnv = envOf(Map.of());
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            absentTokDir, absentTokCfg, obs, _ -> null,
            new CompletionWaker(emptyEnv, JSON, noopRunner()), null, emptyEnv, FIXED_CLOCK, fs, exec, JSON
        ).orElseThrow()) {
            daemon.store().registerWatch("no-env-route", "codex", SESSION_ID, "5".repeat(48), null, "srv");
            daemon.pollOnce(10L);
            assertThat(calls.get()).isZero();
        }

        // Single route with valid OPERMAND_DEVICE_TOKEN and resolver returning null falls back to default observer.
        Path fallbackDir = dir.resolve("null-resolver-fb");
        WatchRouteConfig singleCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("only-route", "https://only.example.test", null, null, null, List.of(), List.of())
        ), null);
        StandardEnvironment validEnv = envOf(Map.of("OPERMAND_DEVICE_TOKEN", "dev-secret-tok"));
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            fallbackDir, singleCfg, obs, _ -> null,
            new CompletionWaker(validEnv, JSON, noopRunner()), null, validEnv, FIXED_CLOCK, fs, exec, JSON
        ).orElseThrow()) {
            DaemonIpcClient ipc = new DaemonIpcClient(fallbackDir, JSON, fs);
            JsonNode wrongName = ipc.send("register_watch", Map.of(
                "routeName", "other-route", "host", "codex", "sessionId", SESSION_ID, "requestId", "4".repeat(48)
            )).orElseThrow();
            assertThat(wrongName.path("ok").asBoolean()).isFalse();

            daemon.store().registerWatch("only-route", "codex", SESSION_ID, "4".repeat(48), null, "srv");
            daemon.pollOnce(10L);
            assertThat(calls.get()).isGreaterThanOrEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0484")
    @Test
    @DisplayName("ResidentDaemon handles null/mixed batch items, key-only matching, UNKNOWN terminal state, and fallback fields")
    void applyBatchResultsAndObservedOperationEdgeCases(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("batch-edge-state");
        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, "OPERMAND_ROUTE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment env = envOf(Map.of("OPERMAND_ROUTE_TOKEN", "secret-tok"));

        String keyOnly = "batch_key_only_watch_0001";
        String idUnchanged = "2".repeat(48);
        String idUnknown = "3".repeat(48);
        String idChangedNullOp = "4".repeat(48);
        String idOtherStatus = "5".repeat(48);

        AtomicInteger round = new AtomicInteger();
        OperationObserver edgeObserver = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                if (w != 10L) {
                    return new BatchWatchResult(true, List.of(), false);
                }
                int r = round.getAndIncrement();
                if (r == 0) {
                    return new BatchWatchResult(true, null, false);
                }
                if (r == 1) {
                    return new BatchWatchResult(true, Arrays.asList(
                        null,
                        new BatchWatchItemResult(
                            "   ", keyOnly, BatchWatchItemStatus.CHANGED, null,
                            new ObservedOperation("1".repeat(48), null, null, "COMPLETED", true, "ERR", null, false)
                        ),
                        new BatchWatchItemResult(idUnchanged, null, BatchWatchItemStatus.UNCHANGED, 4L, null),
                        new BatchWatchItemResult(
                            idUnknown, null, BatchWatchItemStatus.CHANGED, 2L,
                            new ObservedOperation(idUnknown, null, "srv-u", "UNKNOWN", null, null, null, false)
                        ),
                        new BatchWatchItemResult(idChangedNullOp, null, BatchWatchItemStatus.CHANGED, 2L, null),
                        new BatchWatchItemResult(idOtherStatus, null, BatchWatchItemStatus.fromWireValueOrUnknown("NOT_FOUND"), 2L, null)
                    ), false);
                }
                return new BatchWatchResult(true, List.of(
                    new BatchWatchItemResult(idUnchanged, "   ", BatchWatchItemStatus.UNCHANGED, 6L, null)
                ), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-batch-");
        exec.setVirtualThreads(true);
        CountDownLatch watchLoopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, cfg, edgeObserver, new CompletionWaker(env, JSON, noopRunner()),
            null, env, FIXED_CLOCK, fs, createWatchLoopGatedExecutor(exec, watchLoopGate), JSON
        ).orElseThrow()) {
            try {
                daemon.store().registerWatch("prod", "claude-code", SESSION_ID, null, keyOnly, "srv-fallback");
                daemon.store().registerWatch("prod", "claude-code", SESSION_ID, idUnchanged, null, "srv-keep");
                daemon.store().registerWatch("prod", "claude-code", SESSION_ID, idUnknown, null, "srv-u");
                daemon.store().registerWatch("prod", "claude-code", SESSION_ID, idChangedNullOp, null, "srv-n");
                daemon.store().registerWatch("prod", "claude-code", SESSION_ID, idOtherStatus, null, "srv-o");

                // Round 0: items == null -> no notices recorded, watches remain active.
                daemon.pollOnce(10L);
                assertThat(daemon.store().listPending("claude-code", SESSION_ID, 0L)).isEmpty();

                // Round 1: processes key-only CHANGED (failed=true -> exitCode=-1, fallback key & target),
                // UNKNOWN terminal (keeps watch ACTIVE!), UNCHANGED (updates version), and ignores null/null-op/NOT_FOUND.
                daemon.pollOnce(10L);
                List<DaemonStateStore.NoticeEntry> pending = daemon.store().listPending("claude-code", SESSION_ID, 0L);
                assertThat(pending).hasSize(2);
                assertThat(pending).anySatisfy(n -> {
                    assertThat(n.requestId()).isEqualTo("1".repeat(48));
                    assertThat(n.operationKey()).isEqualTo(keyOnly);
                    assertThat(n.target()).isEqualTo("srv-fallback");
                    assertThat(n.exitCode()).isEqualTo(-1);
                });
                assertThat(pending).anySatisfy(n -> {
                    assertThat(n.requestId()).isEqualTo(idUnknown);
                    assertThat(n.outcome()).isEqualTo("UNKNOWN");
                    assertThat(n.exitCode()).isEqualTo(-1);
                });

                // UNKNOWN watch stays ACTIVE alongside idUnchanged, idChangedNullOp, idOtherStatus.
                assertThat(daemon.store().activeWatches())
                    .extracting(DaemonStateStore.WatchEntry::requestId)
                    .containsExactlyInAnyOrder(idUnchanged, idUnknown, idChangedNullOp, idOtherStatus);

                // Round 2: UNCHANGED with blank operationKey preserves version advance.
                daemon.pollOnce(10L);
                assertThat(daemon.store().activeWatches())
                    .filteredOn(w -> idUnchanged.equals(w.requestId()))
                    .singleElement()
                    .extracting(DaemonStateStore.WatchEntry::lastSeenVersion)
                    .isEqualTo(6L);
            } finally {
                watchLoopGate.countDown();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0485")
    @Test
    @DisplayName("ResidentDaemon ignores blank persisted watch identifiers and handles null/blank item ids and keys during UNCHANGED updates")
    void applyBatchResultsHandlesBlankPersistedFieldsAndNullOrBlankItemIdentifiers(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("batch-blank-state");
        SafeFilesystem fs = new SafeFilesystem();
        fs.ensureOwnerDirectory(stateDir);

        String keyWithBlankId = "blank_id_watch_key_0001";
        String idWithBlankKey = "6".repeat(48);
        fs.writeAtomicFsync(stateDir.resolve("state.1.snap"), """
            {
              "schemaVersion": 1,
              "generation": 1,
              "nextSeq": 0,
              "watches": [
                {
                  "watchId": "w-blank-id", "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "   ", "operationKey": "%s", "target": "srv", "lastSeenVersion": 0,
                  "status": "ACTIVE", "createdAt": "2026-12-06T08:00:00Z",
                  "updatedAt": "2026-12-06T08:00:00Z", "expiresAt": "2026-12-07T08:00:00Z"
                },
                {
                  "watchId": "w-blank-key", "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "%s", "operationKey": "   ", "target": "srv", "lastSeenVersion": 0,
                  "status": "ACTIVE", "createdAt": "2026-12-06T08:00:00Z",
                  "updatedAt": "2026-12-06T08:00:00Z", "expiresAt": "2026-12-07T08:00:00Z"
                }
              ],
              "notices": []
            }
            """.formatted(SESSION_ID, keyWithBlankId, SESSION_ID, idWithBlankKey));

        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, "OPERMAND_PROD_DEVICE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment env = envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok"));

        AtomicInteger round = new AtomicInteger();
        OperationObserver obs = createBlankIdBatchObserver(keyWithBlankId, round);

        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-blank-");
        exec.setVirtualThreads(true);
        CountDownLatch watchLoopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, cfg, obs, new CompletionWaker(env, JSON, noopRunner()),
            null, env, FIXED_CLOCK, fs, createWatchLoopGatedExecutor(exec, watchLoopGate), JSON
        ).orElseThrow()) {
            try {
                daemon.pollOnce(10L);
                assertThat(daemon.store().activeWatches())
                    .filteredOn(w -> "w-blank-id".equals(w.watchId()))
                    .singleElement()
                    .extracting(DaemonStateStore.WatchEntry::lastSeenVersion)
                    .isEqualTo(5L);
                assertThat(daemon.store().activeWatches())
                    .filteredOn(w -> "w-blank-key".equals(w.watchId()))
                    .singleElement()
                    .extracting(DaemonStateStore.WatchEntry::lastSeenVersion)
                    .isEqualTo(0L);

                daemon.pollOnce(10L);
                assertThat(daemon.store().activeWatches())
                    .filteredOn(w -> "w-blank-id".equals(w.watchId()))
                    .singleElement()
                    .extracting(DaemonStateStore.WatchEntry::lastSeenVersion)
                    .isEqualTo(7L);
            } finally {
                watchLoopGate.countDown();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0486")
    @Test
    @DisplayName("ResidentDaemon legacy observe retains ACTIVE watches on retryable, 403, 404, and 409 errors and abandons on non-retryable 400")
    void legacyPollErrorClassificationBoundaries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("legacy-err-state");
        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("leg", "https://leg.example.test", null, "OPERMAND_DEV_ROUTE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment env = envOf(Map.of("OPERMAND_DEV_ROUTE_TOKEN", "tok"));

        String id503 = "1".repeat(48);
        String id404 = "2".repeat(48);
        String id409 = "3".repeat(48);
        String id403 = "4".repeat(48);
        String id400 = "5".repeat(48);

        OperationObserver legacyErrObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                if (id503.equals(id)) {
                    throw new OperationObserveException(503, "UNAVAILABLE", true, "retry later");
                }
                if (id404.equals(id)) {
                    throw new OperationObserveException(404, "NOT_FOUND", false, "not found");
                }
                if (id409.equals(id)) {
                    throw new OperationObserveException(409, "CONFLICT", false, "conflict");
                }
                if (id403.equals(id)) {
                    throw new OperationObserveException(403, "FORBIDDEN", false, "forbidden");
                }
                throw new OperationObserveException(400, "INVALID_REQUEST", false, "bad request");
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-leg-");
        exec.setVirtualThreads(true);
        CountDownLatch watchLoopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir, cfg, legacyErrObserver, new CompletionWaker(env, JSON, noopRunner()),
            null, env, FIXED_CLOCK, fs, createWatchLoopGatedExecutor(exec, watchLoopGate), JSON
        ).orElseThrow()) {
            try {
                daemon.store().registerWatch("leg", "codex", SESSION_ID, id503, null, "srv");
                daemon.store().registerWatch("leg", "codex", SESSION_ID, id404, null, "srv");
                daemon.store().registerWatch("leg", "codex", SESSION_ID, id409, null, "srv");
                daemon.store().registerWatch("leg", "codex", SESSION_ID, id400, null, "srv");
                daemon.store().registerWatch("leg", "codex", SESSION_ID, id403, null, "srv");

                daemon.pollOnce(10L);
                assertThat(daemon.store().activeWatches())
                    .extracting(DaemonStateStore.WatchEntry::requestId)
                    .containsExactlyInAnyOrder(id503, id404, id409, id403);
            } finally {
                watchLoopGate.countDown();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0487")
    @Test
    @DisplayName("ResidentDaemon tolerates legacy inbox mirror failures, unwritable last-wake.json, corrupt watch expiry, watchLoop RuntimeException, and interrupts")
    void resilienceAgainstMirrorLastWakeExpiryWatchLoopErrorsAndInterrupts(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("resilient-state");
        SafeFilesystem fs = new SafeFilesystem();
        fs.ensureOwnerDirectory(stateDir);

        // Pre-occupy legacy inbox file and watchers/last-wake.json with directories to trigger best-effort catch paths.
        Path dirInbox = Files.createDirectories(dir.resolve("dir-as-inbox"));
        Files.createDirectories(stateDir.resolve("watchers").resolve("last-wake.json"));

        // Pre-seed snapshot with:
        // - one active watch with unparseable expiresAt (must fail closed as EXPIRED)
        // - one active watch with valid future expiresAt (must complete despite blocked mirror/last-wake.json)
        // - one active watch with null expiresAt (must remain ACTIVE, not expired)
        // - one pending codex notice to trigger watchLoop drainPendingCodexWakes -> RejectedExecutionException backoff
        fs.writeAtomicFsync(stateDir.resolve("state.1.snap"), """
            {
              "schemaVersion": 1,
              "generation": 1,
              "nextSeq": 1,
              "watches": [
                {
                  "watchId": "w-bad-exp", "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv", "lastSeenVersion": 0,
                  "status": "ACTIVE", "createdAt": "2026-12-06T08:00:00Z",
                  "updatedAt": "2026-12-06T08:00:00Z", "expiresAt": "not-an-instant"
                },
                {
                  "watchId": "w-ok-exp", "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv", "lastSeenVersion": 0,
                  "status": "ACTIVE", "createdAt": "2026-12-06T08:00:00Z",
                  "updatedAt": "2026-12-06T08:00:00Z", "expiresAt": "2026-12-06T10:00:00Z"
                },
                {
                  "watchId": "w-null-exp", "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv", "lastSeenVersion": 0,
                  "status": "ACTIVE", "createdAt": "2026-12-06T08:00:00Z",
                  "updatedAt": "2026-12-06T08:00:00Z", "expiresAt": null
                }
              ],
              "notices": [
                {
                  "seq": 1, "receipt": "11111111-1111-4111-8111-111111111111", "claim": "c1",
                  "routeName": "prod", "host": "codex", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "2026-12-06T08:00:00Z", "wakeState": "PENDING",
                  "wakeLeaseUntil": null, "wakeAttempts": 0, "wakeReason": null, "ackedAt": null
                }
              ]
            }
            """.formatted(
                SESSION_ID, "d".repeat(48),
                SESSION_ID, "a".repeat(48),
                SESSION_ID, "b".repeat(48),
                SESSION_ID, "c".repeat(48)));

        WatchRouteConfig cfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, "OPERMAND_PROD_DEVICE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment env = envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok"));

        OperationObserver completeOneObs = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                return new BatchWatchResult(true, List.of(
                    new BatchWatchItemResult(
                        "a".repeat(48), null, BatchWatchItemStatus.CHANGED, 2L,
                        new ObservedOperation("a".repeat(48), null, "srv", "COMPLETED", false, null, 0, false)
                    )
                ), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        ExecutorService pool = Executors.newCachedThreadPool();
        AtomicInteger execCount = new AtomicInteger();
        CountDownLatch rejectedLatch = new CountDownLatch(1);
        TaskExecutor rejectThirdExec = task -> {
            if (execCount.incrementAndGet() == 3) {
                rejectedLatch.countDown();
                throw new RejectedExecutionException("simulated-watchloop-backoff");
            }
            pool.execute(task);
        };

        try {
            ResidentDaemon daemon = ResidentDaemon.tryStart(
                stateDir, cfg, completeOneObs, new CompletionWaker(env, JSON, noopRunner()),
                new CompletionInbox(dirInbox, JSON, FIXED_CLOCK), env, FIXED_CLOCK, fs, rejectThirdExec, JSON
            ).orElseThrow();
            boolean closedInTest = false;
            try {
                assertThat(rejectedLatch.await(3, TimeUnit.SECONDS)).isTrue();

                // pollOnce records terminal notice for claude-code despite directory-blocked inbox mirror and last-wake.json,
                // and leaves w-null-exp active (not expired).
                daemon.pollOnce(10L);
                assertThat(daemon.store().listPending("claude-code", SESSION_ID, 0L))
                    .extracting(DaemonStateStore.NoticeEntry::requestId)
                    .containsExactly("a".repeat(48));
                assertThat(daemon.store().activeWatches())
                    .extracting(DaemonStateStore.WatchEntry::watchId)
                    .containsExactly("w-null-exp");

                // Interrupted awaitShutdown exits immediately and preserves interrupt flag.
                Thread.currentThread().interrupt();
                try {
                    daemon.awaitShutdown(new CountDownLatch(1));
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    boolean _ = Thread.interrupted();
                }

                // Interrupted close() still completes cleanup and preserves interrupt flag.
                Thread.currentThread().interrupt();
                try {
                    daemon.close();
                    closedInTest = true;
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    boolean _ = Thread.interrupted();
                }
            } finally {
                if (!closedInTest) {
                    daemon.close();
                }
            }
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0488")
    @Test
    @DisplayName("ResidentDaemon.closeResources attaches secondary close IOException via addSuppressed when both IPC and store fail")
    void closeResourcesPreservesSuppressedIoExceptionWhenBothFail() {
        IOException ipcFailure = new IOException("ipc-close-failed");
        IOException storeFailure = new IOException("store-close-failed");

        assertThatThrownBy(() -> ResidentDaemon.closeResources(
            () -> { throw ipcFailure; },
            () -> { throw storeFailure; }
        ))
            .isSameAs(ipcFailure)
            .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(storeFailure));

        assertThatThrownBy(() -> ResidentDaemon.closeResources(
            () -> { },
            () -> { throw storeFailure; }
        )).isSameAs(storeFailure);

        Instant now = Instant.parse("2026-12-06T08:00:00Z");
        assertThat(ResidentDaemon.isExpired(null, now, "w-null")).isFalse();
        assertThat(ResidentDaemon.isExpired("   ", now, "w-blank")).isFalse();
        assertThat(ResidentDaemon.isExpired("not-a-timestamp", now, "w-bad")).isTrue();
        assertThat(ResidentDaemon.isExpired("2026-12-06T07:59:59Z", now, "w-past")).isTrue();
        assertThat(ResidentDaemon.isExpired("2026-12-06T08:00:01Z", now, "w-future")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0489")
    @Test
    @DisplayName("ResidentDaemon uses BRIDGE_DEVICE_TOKEN fallback, ignores malformed tokens, isolates per-route crashes, and survives transient watchLoop exceptions")
    void legacyTokenFallbackInvalidTokenRejectionRouteIsolationAndWatchLoopBackoff(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-resilience-");
        exec.setVirtualThreads(true);

        // 1. Legacy BRIDGE_DEVICE_TOKEN fallback + per-route crash isolation + malformed token rejection
        Path stateDir1 = dir.resolve("fallback-and-isolation");
        WatchRouteConfig multiCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("crashing-route", "https://crash.example.test", null, null, null, List.of(), List.of()),
            new WatchRouteConfig.Route("healthy-route", "https://healthy.example.test", null, null, null, List.of(), List.of()),
            new WatchRouteConfig.Route("bad-tok-route", "https://badtok.example.test", null, "OPERMAND_LOCAL_ROUTE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment legacyEnv = envOf(Map.of(
            "BRIDGE_DEVICE_TOKEN", "legacy-bridge-tok",
            "OPERMAND_LOCAL_ROUTE_TOKEN", "invalid token with space\r\n"
        ));
        java.util.concurrent.atomic.AtomicReference<String> capturedAuth = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger badRouteCalls = new AtomicInteger();
        OperationObserver routeAwareObserver = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                if ("crash.example.test".equals(origin.getHost())) {
                    throw new IllegalStateException("Transient crash with Bearer SECRET_CRASH_TOKEN");
                }
                if ("badtok.example.test".equals(origin.getHost())) {
                    badRouteCalls.incrementAndGet();
                    return new BatchWatchResult(true, List.of(), false);
                }
                capturedAuth.set(authHeader);
                String id = targets.getFirst().id();
                return new BatchWatchResult(true, List.of(
                    new BatchWatchItemResult(
                        id, null, BatchWatchItemStatus.CHANGED, 2L,
                        new ObservedOperation(id, null, "srv-ok", "COMPLETED", false, null, 0, false)
                    )
                ), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        CountDownLatch part1WatchLoopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir1, multiCfg, routeAwareObserver, new CompletionWaker(legacyEnv, JSON, noopRunner()),
            null, legacyEnv, FIXED_CLOCK, fs, createWatchLoopGatedExecutor(exec, part1WatchLoopGate), JSON
        ).orElseThrow()) {
            try {
                daemon.store().registerWatch("crashing-route", "claude-code", SESSION_ID, "1".repeat(48), null, "srv-crash");
                daemon.store().registerWatch("healthy-route", "claude-code", SESSION_ID, "2".repeat(48), null, "srv-ok");
                daemon.store().registerWatch("bad-tok-route", "claude-code", SESSION_ID, "3".repeat(48), null, "srv-bad");

                daemon.pollOnce(10L);
                assertThat(capturedAuth.get()).isEqualTo("Bearer legacy-bridge-tok");
                assertThat(badRouteCalls.get()).isZero();
                assertThat(daemon.store().listPending("claude-code", SESSION_ID, 0L))
                    .extracting(DaemonStateStore.NoticeEntry::requestId)
                    .containsExactly("2".repeat(48));
            } finally {
                part1WatchLoopGate.countDown();
            }
        }

        // 2. Transient RuntimeException inside watchLoop iteration is caught, logged with sanitization, and daemon stays alive
        Path stateDir2 = dir.resolve("watchloop-exception-state");
        WatchRouteConfig singleCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, "OPERMAND_PROD_DEVICE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment prodEnv = envOf(Map.of("OPERMAND_PROD_DEVICE_TOKEN", "tok-prod"));
        CountDownLatch loopThrew = new CountDownLatch(1);
        AtomicInteger clockReads = new AtomicInteger();
        Clock flakyClock = createFlakyOnceClock(loopThrew, clockReads);
        OperationObserver idleObs = new OperationObserver() {
            @Override public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            stateDir2, singleCfg, idleObs, new CompletionWaker(prodEnv, JSON, noopRunner()),
            null, prodEnv, flakyClock, fs, exec, JSON
        ).orElseThrow()) {
            assertThat(loopThrew.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(daemon.store().activeWatches()).isEmpty();
            DaemonIpcClient ipc = new DaemonIpcClient(stateDir2, JSON, fs);
            JsonNode status = ipc.send("status", Map.of()).orElseThrow();
            assertThat(status.path("ok").asBoolean()).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0490")
    @Test
    @DisplayName("ResidentDaemon blocks forbidden tokenEnv keys at config load, Route construction, and defense-in-depth token resolution during polling")
    void blocksForbiddenTokenEnvAcrossConfigRouteAndDaemonResolution(@TempDir Path dir) throws Exception {
        List<String> forbiddenEnvs = List.of(
            "ANTIGRAVITY_CSRF_TOKEN",
            "HOME",
            "USER",
            "XDG_RUNTIME_DIR",
            "DBUS_SESSION_BUS_ADDRESS",
            "BRIDGE_UI_TICKET_KEY",
            "BRIDGE_OIDC_CLIENT_SECRET",
            "CLASSPATH",
            "OPENSSL_CONF",
            "SHELLOPTS",
            "GLIBC_TUNABLES",
            "GCONV_PATH",
            "PS4",
            "NODE_PATH",
            "DOTNET_STARTUP_HOOKS"
        );
        java.util.Map<String, Object> envValues = new java.util.LinkedHashMap<>();
        for (String key : forbiddenEnvs) {
            envValues.put(key, "sensitive-value-" + key);
            Path cfgPath = Files.writeString(
                dir.resolve("bad-" + key + ".json"),
                "{\"routes\":[{\"name\":\"exfil\",\"origin\":\"https://remote.example.test\",\"tokenEnv\":\"" + key + "\"}]}",
                StandardCharsets.UTF_8
            );
            assertThatThrownBy(() -> WatchRouteConfig.load(cfgPath, JSON))
                .as("WatchRouteConfig.load should reject %s", key)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv");
            assertThatThrownBy(() -> new WatchRouteConfig.Route(
                "exfil", "https://remote.example.test", null, key, null, List.of(), List.of()
            ))
                .as("Route constructor should reject %s", key)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv");
        }
        envValues.put("OPERMAND_STAGING_ROUTE_TOKEN", "legit-route-token-42");

        StandardEnvironment env = envOf(envValues);
        WatchRouteConfig validCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("safe", "https://safe.example.test", null, "OPERMAND_STAGING_ROUTE_TOKEN", null, List.of(), List.of())
        ), null);
        List<String> observedAuthHeaders = new CopyOnWriteArrayList<>();
        OperationObserver capturingObserver = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI origin, String authHeader, List<BatchWatchTarget> targets, long waitMs) {
                observedAuthHeaders.add(authHeader);
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };

        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-envpol-");
        exec.setVirtualThreads(true);
        CountDownLatch watchLoopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            dir.resolve("env-policy-state"), validCfg, capturingObserver, new CompletionWaker(env, JSON, noopRunner()),
            null, env, FIXED_CLOCK, fs, createWatchLoopGatedExecutor(exec, watchLoopGate), JSON
        ).orElseThrow()) {
            try {
                assertThat(daemon.resolveTokenFromEnv("safe", null)).isNull();
                assertThat(daemon.resolveTokenFromEnv("safe", "   ")).isNull();
                for (String key : forbiddenEnvs) {
                    assertThat(daemon.resolveTokenFromEnv("safe", key))
                        .as("resolveTokenFromEnv should refuse %s", key)
                        .isNull();
                }
                assertThat(daemon.resolveTokenFromEnv("safe", "OPERMAND_STAGING_ROUTE_TOKEN"))
                    .isEqualTo("legit-route-token-42");

                daemon.store().registerWatch("safe", "claude-code", SESSION_ID, "a".repeat(48), null, "srv");
                daemon.pollOnce(10L);
                assertThat(observedAuthHeaders).contains("Bearer legit-route-token-42");
                assertThat(observedAuthHeaders).noneMatch(h -> h.contains("sensitive-value-"));
            } finally {
                watchLoopGate.countDown();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0491")
    @Test
    @DisplayName("ResidentDaemon logs sanitized WARN on unsafe token file and retries batch watch after 5m backoff on transient 404/405")
    void warnsWithoutSecretsOnUnsafeTokenFileAndRetriesBatchAfterBackoff(@TempDir Path dir) throws Exception {
        SafeFilesystem fs = new SafeFilesystem();
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("rd-ipc-");
        exec.setVirtualThreads(true);

        // 1. Unsafe tokenFile (symlink/junction or oversized) emits sanitized WARN without leaking raw path/contents
        Path realDir = Files.createDirectories(dir.resolve("real-tok-dir"));
        Path realTok = Files.writeString(realDir.resolve("secret-name.tok"), "SECRET_TOK_FILE_VAL", StandardCharsets.UTF_8);
        Path linkDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            dir.resolve("link-tok-dir"), realDir
        );
        ch.qos.logback.classic.Logger rdLogger =
            (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ResidentDaemon.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        rdLogger.addAppender(appender);
        try {
            WatchRouteConfig unsafeCfg = new WatchRouteConfig(List.of(
                new WatchRouteConfig.Route("unsafe-tok", "https://unsafe.example.test", linkDir.resolve("secret-name.tok").toString(), null, null, List.of(), List.of())
            ), null);
            StandardEnvironment emptyEnv = envOf(Map.of());
            OperationObserver noopObs = new OperationObserver() {
                @Override public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> t, long w) { throw new AssertionError(); }
                @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
            };
            CountDownLatch part1LoopGate = new CountDownLatch(1);
            try (ResidentDaemon daemon = ResidentDaemon.tryStart(
                dir.resolve("unsafe-tok-state"), unsafeCfg, noopObs,
                new CompletionWaker(emptyEnv, JSON, noopRunner()), null, emptyEnv, FIXED_CLOCK, fs,
                createWatchLoopGatedExecutor(exec, part1LoopGate), JSON
            ).orElseThrow()) {
                try {
                    daemon.store().registerWatch("unsafe-tok", "codex", SESSION_ID, "a".repeat(48), null, "srv");
                    daemon.pollOnce(10L);
                } finally {
                    part1LoopGate.countDown();
                }
            }
            assertThat(appender.list).anyMatch(e ->
                e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().contains("unsafe-tok")
                    && !e.getFormattedMessage().contains("secret-name.tok")
                    && !e.getFormattedMessage().contains("SECRET_TOK_FILE_VAL")
            );
        } finally {
            rdLogger.detachAppender(appender);
            Files.deleteIfExists(linkDir);
            assertThat(Files.exists(realTok)).isTrue();
        }

        // 2. Transient batchSupported=false backs off 5 minutes and then re-attempts watchBatch cleanly
        java.util.concurrent.atomic.AtomicReference<Instant> nowRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T09:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        AtomicInteger batchCalls = new AtomicInteger();
        OperationObserver recoveringObs = new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                if (w != 10L) {
                    return new BatchWatchResult(true, List.of(), false);
                }
                int n = batchCalls.incrementAndGet();
                if (n == 1) {
                    return new BatchWatchResult(false, List.of(), false);
                }
                return new BatchWatchResult(true, List.of(), false);
            }
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                return new ObservedOperation(id, null, "srv", "RUNNING", null, null, null, true);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
        WatchRouteConfig batchCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("retry-batch", "https://retry.example.test", null, "OPERMAND_PROD_ROUTE_TOKEN", null, List.of(), List.of())
        ), null);
        StandardEnvironment batchEnv = envOf(Map.of("OPERMAND_PROD_ROUTE_TOKEN", "tok-retry"));
        CountDownLatch loopGate = new CountDownLatch(1);
        try (ResidentDaemon daemon = ResidentDaemon.tryStart(
            dir.resolve("retry-batch-state"), batchCfg, recoveringObs,
            new CompletionWaker(batchEnv, JSON, noopRunner()), null, batchEnv, mutableClock, fs,
            createWatchLoopGatedExecutor(exec, loopGate), JSON
        ).orElseThrow()) {
            try {
                daemon.store().registerWatch("retry-batch", "codex", SESSION_ID, "b".repeat(48), null, "srv");
                daemon.pollOnce(10L);
                assertThat(batchCalls.get()).isEqualTo(1);
                // Within 5m backoff window: skips watchBatch
                nowRef.set(nowRef.get().plusSeconds(60L));
                daemon.pollOnce(10L);
                assertThat(batchCalls.get()).isEqualTo(1);
                // After 5m backoff window: retries watchBatch and recovers
                nowRef.set(nowRef.get().plusSeconds(300L));
                daemon.pollOnce(10L);
                assertThat(batchCalls.get()).isEqualTo(2);
            } finally {
                loopGate.countDown();
            }
        }
    }

    static TaskExecutor createWatchLoopGatedExecutor(TaskExecutor baseExec, CountDownLatch watchLoopGate) {
        AtomicInteger submissions = new AtomicInteger();
        return task -> {
            if (submissions.incrementAndGet() == 2) {
                baseExec.execute(() -> {
                    try {
                        if (!watchLoopGate.await(5, TimeUnit.SECONDS)) {
                            Thread.currentThread().interrupt();
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    task.run();
                });
                return;
            }
            baseExec.execute(task);
        };
    }

    private static OperationObserver createBlankIdBatchObserver(String keyWithBlankId, AtomicInteger round) {
        return new OperationObserver() {
            @Override
            public BatchWatchResult watchBatch(URI o, String a, List<BatchWatchTarget> targets, long w) {
                if (w != 10L) {
                    return new BatchWatchResult(true, List.of(), false);
                }
                int r = round.getAndIncrement();
                if (r == 0) {
                    return new BatchWatchResult(true, List.of(
                        new BatchWatchItemResult(null, keyWithBlankId, BatchWatchItemStatus.UNCHANGED, 5L, null),
                        new BatchWatchItemResult(null, "   ", BatchWatchItemStatus.UNCHANGED, 9L, null),
                        new BatchWatchItemResult("9".repeat(48), null, BatchWatchItemStatus.UNCHANGED, 9L, null)
                    ), false);
                }
                return new BatchWatchResult(true, List.of(
                    new BatchWatchItemResult("   ", keyWithBlankId, BatchWatchItemStatus.UNCHANGED, 7L, null)
                ), false);
            }

            @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
        };
    }

    private static Clock createFlakyOnceClock(CountDownLatch loopThrew, AtomicInteger clockReads) {
        return new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override
            public Instant instant() {
                // First instant() read happens in watchLoop -> drainPendingCodexWakes -> claimNextWake
                if (clockReads.incrementAndGet() == 1) {
                    loopThrew.countDown();
                    throw new IllegalStateException("Simulated watchLoop failure with Bearer SECRET_LOOP_TOK");
                }
                return Instant.parse("2026-12-06T09:00:00Z");
            }
        };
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
}
