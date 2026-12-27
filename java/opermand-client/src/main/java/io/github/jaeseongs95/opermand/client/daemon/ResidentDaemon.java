package io.github.jaeseongs95.opermand.client.daemon;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.task.TaskExecutor;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.BearerTokens;
import io.github.jaeseongs95.opermand.client.ClientEnvPolicy;
import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.TerminalOperationStates;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.inbox.CompletionNotice;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.BatchWatchItemStatus;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.WakeOutcome;
import io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig;

/**
 * Single OS-resident PC daemon ({@code opermand-client daemon}) managing:
 * <ul>
 *   <li>Single-writer durable {@link DaemonStateStore} under an OS-held {@code daemon.lock}</li>
 *   <li>Authenticated static-trust local IPC ({@link DaemonIpcServer}) rejecting dynamic origins/tokens/executables</li>
 *   <li>One multiplexed server subscriber per route ({@code POST /api/operations/watch} with automatic fallback to
 *       {@code v4.2.2} per-operation endpoints)</li>
 *   <li>Host-adaptive delivery (Claude {@code wait_next(afterSeq)}, Codex {@code codex queue --resume},
 *       and Antigravity Pattern S1 Sidecar atomic wake leases)</li>
 * </ul>
 */
public final class ResidentDaemon implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(ResidentDaemon.class);
    private static final long DEFAULT_BATCH_WAIT_MS = 25_000L;
    private static final long IDLE_POLL_SLEEP_MS = 5_000L;
    private static final long SIDECAR_HEARTBEAT_TTL_MS = 30_000L;
    private static final long CODEX_LEASE_MS = 30_000L;
    private static final long CODEX_RETRY_DELAY_MS = 1_500L;
    private static final int MAX_TRANSIENT_WAKE_ATTEMPTS = 4;
    private static final int MAX_BATCH_SIZE = 64;
    private static final Duration BATCH_UNSUPPORTED_BACKOFF = Duration.ofMinutes(5);
    private static final Duration INITIAL_ROUTE_BACKOFF = Duration.ofSeconds(1);
    private static final Duration AUTH_ROUTE_BACKOFF = Duration.ofSeconds(30);
    private static final Duration MAX_ROUTE_BACKOFF = Duration.ofSeconds(60);
    private static final long MIN_BACKOFF_SLEEP_MS = 50L;

    private static final long DEFAULT_ASYNC_CLOSE_DELAY_MS = 15L;

    private final Path stateDir;
    private final WatchRouteConfig routeConfig;
    private final OperationObserver observer;
    private final Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver;
    private final CompletionWaker waker;
    private final CompletionInbox legacyInboxMirror;
    private final Environment environment;
    private final Clock clock;
    private final SafeFilesystem fs;
    private final TaskExecutor executor;
    private final JsonMapper jsonMapper;
    private final TerminalOperationStates terminalStates = new TerminalOperationStates();

    private final DaemonStateStore store;
    private final DaemonIpcServer ipcServer;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean asyncCloseScheduled = new AtomicBoolean(false);
    private final long asyncCloseDelayMs;
    private final CountDownLatch closeDelayLatch = new CountDownLatch(1);
    private final CountDownLatch watchLoopDone = new CountDownLatch(1);
    private boolean closed;
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private final Object pollSignal = new Object();
    private final ConcurrentHashMap<String, Instant> routeBatchRetryAfter = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> routeBatchOffset = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RouteBackoffState> routeBackoffs = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> lastSidecarHeartbeat = new AtomicReference<>();

    private record RouteBackoffState(int failures, Instant retryAfter) {
    }

    private enum RoutePollOutcome {
        OK,
        TRANSIENT_FAILURE,
        AUTH_OR_CONFIG_FAILURE
    }

    private ResidentDaemon(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper,
        DaemonStateStore store
    ) {
        this(stateDir, routeConfig, observer, routeObserverResolver, waker, legacyInboxMirror, environment, clock, fs, executor, jsonMapper, store,
            DEFAULT_ASYNC_CLOSE_DELAY_MS);
    }

    private ResidentDaemon(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper,
        DaemonStateStore store,
        long asyncCloseDelayMs
    ) {
        this(stateDir, routeConfig, observer, routeObserverResolver, waker, legacyInboxMirror, environment, clock, fs,
            executor, jsonMapper, store, asyncCloseDelayMs, true);
    }

    private ResidentDaemon(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper,
        DaemonStateStore store,
        long asyncCloseDelayMs,
        boolean startWatchLoop
    ) {
        this.stateDir = stateDir;
        this.routeConfig = routeConfig;
        this.observer = observer;
        this.routeObserverResolver = routeObserverResolver != null ? routeObserverResolver : ignored -> observer;
        this.waker = waker;
        this.legacyInboxMirror = legacyInboxMirror;
        this.environment = environment;
        this.clock = clock;
        this.fs = fs;
        this.executor = executor;
        this.jsonMapper = jsonMapper;
        this.store = store;
        this.asyncCloseDelayMs = Math.max(0L, asyncCloseDelayMs);
        this.ipcServer = new DaemonIpcServer(stateDir, jsonMapper, fs, executor, this::handleIpc);
        if (startWatchLoop) {
            try {
                this.executor.execute(this::watchLoop);
            } catch (RuntimeException | Error ex) {
                DaemonStateStore.closeQuietly(this.ipcServer, ex);
                throw ex;
            }
        } else {
            this.watchLoopDone.countDown();
        }
    }

    public static Optional<ResidentDaemon> tryStart(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper
    ) {
        return tryStart(
            stateDir, routeConfig, observer, ignored -> observer,
            waker, legacyInboxMirror, environment, clock, fs, executor, jsonMapper, true
        );
    }

    public static Optional<ResidentDaemon> tryStart(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper
    ) {
        return tryStart(
            stateDir, routeConfig, observer, routeObserverResolver,
            waker, legacyInboxMirror, environment, clock, fs, executor, jsonMapper, true
        );
    }

    static Optional<ResidentDaemon> tryStart(
        Path stateDir,
        WatchRouteConfig routeConfig,
        OperationObserver observer,
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver,
        CompletionWaker waker,
        CompletionInbox legacyInboxMirror,
        Environment environment,
        Clock clock,
        SafeFilesystem fs,
        TaskExecutor executor,
        JsonMapper jsonMapper,
        boolean startWatchLoop
    ) {
        Optional<DaemonStateStore> opened = DaemonStateStore.tryOpen(stateDir, jsonMapper, clock, fs);
        if (opened.isEmpty()) {
            return Optional.empty();
        }
        DaemonStateStore store = opened.orElseThrow();
        try {
            return Optional.of(new ResidentDaemon(
                stateDir, routeConfig, observer, routeObserverResolver, waker,
                legacyInboxMirror, environment, clock, fs, executor, jsonMapper, store,
                DEFAULT_ASYNC_CLOSE_DELAY_MS, startWatchLoop
            ));
        } catch (RuntimeException | Error ex) {
            DaemonStateStore.closeQuietly(store, ex);
            throw ex;
        }
    }

    public String transport() {
        return ipcServer.transport();
    }

    public boolean isSidecarRelayConnected() {
        Instant last = lastSidecarHeartbeat.get();
        return last != null && last.plusMillis(SIDECAR_HEARTBEAT_TTL_MS).isAfter(clock.instant());
    }

    public DaemonStateStore store() {
        return store;
    }

    /** Executes one poll cycle synchronously (also useful for deterministic tests). */
    public void pollOnce(long waitMs) {
        pollOnceWithNextDelayMs(waitMs);
    }

    /**
     * Executes one poll cycle for routes not currently in backoff. Returns {@code 0L} when at least one route
     * was polled cleanly or no active routes remain; otherwise returns the positive delay until the earliest
     * backed-off route becomes eligible again so {@link #watchLoop()} sleeps instead of hot-looping.
     */
    long pollOnceWithNextDelayMs(long waitMs) {
        drainPendingCodexWakes();
        List<DaemonStateStore.WatchEntry> active = store.activeWatches();
        if (active.isEmpty()) {
            return 0L;
        }
        Instant now = clock.instant();
        Map<String, List<DaemonStateStore.WatchEntry>> byRoute = new LinkedHashMap<>();
        for (DaemonStateStore.WatchEntry w : active) {
            if (isExpired(w)) {
                store.updateWatchProgress(w.watchId(), w.requestId(), w.operationKey(), w.target(), w.lastSeenVersion(), WatchState.EXPIRED);
                continue;
            }
            byRoute.computeIfAbsent(w.routeName(), ignored -> new ArrayList<>()).add(w);
        }
        if (byRoute.isEmpty()) {
            return 0L;
        }
        boolean polledAnyHealthy = false;
        long earliestWaitMs = Long.MAX_VALUE;
        for (Map.Entry<String, List<DaemonStateStore.WatchEntry>> entry : byRoute.entrySet()) {
            String routeName = entry.getKey();
            RouteBackoffState existing = routeBackoffs.get(routeName);
            if (existing != null && now.isBefore(existing.retryAfter())) {
                earliestWaitMs = Math.min(earliestWaitMs, remainingMillis(now, existing.retryAfter()));
                continue;
            }
            try {
                RoutePollOutcome outcome = pollRoute(routeName, entry.getValue(), waitMs);
                if (outcome == RoutePollOutcome.OK) {
                    routeBackoffs.remove(routeName);
                    polledAnyHealthy = true;
                } else {
                    Instant retryAfter = recordRouteFailure(routeName, outcome == RoutePollOutcome.AUTH_OR_CONFIG_FAILURE, now);
                    earliestWaitMs = Math.min(earliestWaitMs, remainingMillis(now, retryAfter));
                }
            } catch (RuntimeException ex) {
                boolean authFailure = isAuthOrAccessFailure(ex);
                Instant retryAfter = recordRouteFailure(routeName, authFailure, now);
                long delayMs = remainingMillis(now, retryAfter);
                earliestWaitMs = Math.min(earliestWaitMs, delayMs);
                // Isolate per-route failures (e.g. bad token file/reparse point or transient observer crash)
                // so sibling healthy routes continue polling in the same cycle while failing routes back off.
                LOG.warn(
                    "Polling route '{}' failed ({}): {}; backing off {}ms and continuing with remaining routes",
                    routeName,
                    ex.getClass().getSimpleName(),
                    BearerTokens.sanitizeExceptionMessage(ex.getMessage()),
                    delayMs
                );
            }
        }
        if (polledAnyHealthy || earliestWaitMs == Long.MAX_VALUE) {
            return 0L;
        }
        return earliestWaitMs;
    }

    private Instant recordRouteFailure(String routeName, boolean authOrConfig, Instant now) {
        RouteBackoffState updated = routeBackoffs.compute(routeName, (ignored, prev) -> {
            int failures = prev == null ? 1 : Math.min(prev.failures() + 1, 16);
            Duration delay = authOrConfig
                ? (failures <= 1 ? AUTH_ROUTE_BACKOFF : MAX_ROUTE_BACKOFF)
                : boundedExponentialBackoff(failures);
            return new RouteBackoffState(failures, now.plus(delay));
        });
        return updated.retryAfter();
    }

    private static Duration boundedExponentialBackoff(int failures) {
        long baseMs = INITIAL_ROUTE_BACKOFF.toMillis();
        long shift = Math.clamp(failures - 1, 0, 6);
        long delayMs = Math.min(baseMs << shift, MAX_ROUTE_BACKOFF.toMillis());
        return Duration.ofMillis(delayMs);
    }

    private static boolean isAuthOrAccessFailure(RuntimeException ex) {
        if (ex instanceof OperationObserver.OperationObserveException obs) {
            int status = obs.statusCode();
            return status == 302 || status == 401 || status == 403
                || "CLOUDFLARE_ACCESS_AUTH_REQUIRED".equals(obs.errorCode());
        }
        return false;
    }

    private static long remainingMillis(Instant now, Instant target) {
        return Math.max(MIN_BACKOFF_SLEEP_MS, Duration.between(now, target).toMillis());
    }

    private void watchLoop() {
        long backoffMs = 1_000L;
        try {
            while (running.get()) {
                try {
                    drainPendingCodexWakes();
                    List<DaemonStateStore.WatchEntry> active = store.activeWatches();
                    if (active.isEmpty()) {
                        awaitSignal(IDLE_POLL_SLEEP_MS);
                        continue;
                    }
                    long nextDelayMs = pollOnceWithNextDelayMs(DEFAULT_BATCH_WAIT_MS);
                    if (nextDelayMs > 0L) {
                        awaitSignal(Math.clamp(nextDelayMs, MIN_BACKOFF_SLEEP_MS, MAX_ROUTE_BACKOFF.toMillis()));
                    }
                    backoffMs = 1_000L;
                } catch (RuntimeException ex) {
                    LOG.warn(
                        "Daemon watch loop iteration failed ({}): {}; backing off {}ms",
                        ex.getClass().getSimpleName(),
                        BearerTokens.sanitizeExceptionMessage(ex.getMessage()),
                        backoffMs
                    );
                    awaitSignal(backoffMs);
                    backoffMs = Math.min(backoffMs * 2L, 30_000L);
                }
            }
        } finally {
            watchLoopDone.countDown();
        }
    }

    private RoutePollOutcome pollRoute(String routeName, List<DaemonStateStore.WatchEntry> watches, long waitMs) {
        WatchRouteConfig.Route route = resolveStaticRoute(routeName);
        if (route == null) {
            return RoutePollOutcome.AUTH_OR_CONFIG_FAILURE;
        }
        String token = resolveRouteToken(route);
        if (token == null || token.isBlank()) {
            return RoutePollOutcome.AUTH_OR_CONFIG_FAILURE;
        }
        OperationObserver routeObserver = resolveRouteObserver(route);
        String authHeader = BearerTokens.formatBearerHeader(token);
        URI origin = URI.create(route.origin());
        Instant now = clock.instant();
        Instant retryAfter = routeBatchRetryAfter.get(routeName);
        boolean useBatch = retryAfter == null || !now.isBefore(retryAfter);
        if (useBatch) {
            if (watches.size() <= MAX_BATCH_SIZE) {
                if (pollBatchChunk(routeName, origin, authHeader, routeObserver, watches, waitMs)) {
                    routeBatchRetryAfter.remove(routeName);
                    return RoutePollOutcome.OK;
                }
            } else {
                int total = watches.size();
                int startOffset = Math.floorMod(routeBatchOffset.getOrDefault(routeName, 0), total);
                int chunks = (total + MAX_BATCH_SIZE - 1) / MAX_BATCH_SIZE;
                long chunkWaitMs = waitMs <= 250L ? waitMs : Math.clamp(waitMs / chunks, 250L, waitMs);
                boolean batchOk = true;
                for (int offset = 0; offset < total; offset += MAX_BATCH_SIZE) {
                    int end = Math.min(offset + MAX_BATCH_SIZE, total);
                    List<DaemonStateStore.WatchEntry> chunk = new ArrayList<>(end - offset);
                    for (int i = offset; i < end; i++) {
                        chunk.add(watches.get((startOffset + i) % total));
                    }
                    long thisWait = (offset + MAX_BATCH_SIZE >= total) ? chunkWaitMs : 0L;
                    if (!pollBatchChunk(routeName, origin, authHeader, routeObserver, chunk, thisWait)) {
                        batchOk = false;
                        break;
                    }
                }
                routeBatchOffset.put(routeName, (startOffset + MAX_BATCH_SIZE) % total);
                if (batchOk) {
                    routeBatchRetryAfter.remove(routeName);
                    return RoutePollOutcome.OK;
                }
            }
            routeBatchRetryAfter.put(routeName, now.plus(BATCH_UNSUPPORTED_BACKOFF));
        }
        // Graceful fallback for <= v4.2.2 servers without POST /api/operations/watch.
        long perOpWait = watches.size() == 1 ? waitMs : Math.min(waitMs, 2_000L);
        RoutePollOutcome aggregate = RoutePollOutcome.OK;
        for (DaemonStateStore.WatchEntry w : watches) {
            RoutePollOutcome opOutcome = pollSingleLegacy(routeName, origin, authHeader, routeObserver, w, perOpWait);
            if (opOutcome == RoutePollOutcome.AUTH_OR_CONFIG_FAILURE) {
                aggregate = RoutePollOutcome.AUTH_OR_CONFIG_FAILURE;
            } else if (opOutcome == RoutePollOutcome.TRANSIENT_FAILURE && aggregate == RoutePollOutcome.OK) {
                aggregate = RoutePollOutcome.TRANSIENT_FAILURE;
            }
        }
        return aggregate;
    }

    private OperationObserver resolveRouteObserver(WatchRouteConfig.Route route) {
        OperationObserver resolved = routeObserverResolver.apply(route);
        return resolved != null ? resolved : observer;
    }

    private boolean pollBatchChunk(
        String routeName,
        URI origin,
        String authHeader,
        OperationObserver routeObserver,
        List<DaemonStateStore.WatchEntry> batch,
        long waitMs
    ) {
        List<OperationObserver.BatchWatchTarget> targets = new ArrayList<>(batch.size());
        for (DaemonStateStore.WatchEntry w : batch) {
            targets.add(new OperationObserver.BatchWatchTarget(w.requestId(), w.operationKey(), w.lastSeenVersion()));
        }
        OperationObserver.BatchWatchResult result = routeObserver.watchBatch(origin, authHeader, targets, waitMs);
        if (!result.batchSupported()) {
            return false;
        }
        applyBatchResults(routeName, batch, result.items());
        return true;
    }

    private void applyBatchResults(
        String routeName,
        List<DaemonStateStore.WatchEntry> requested,
        List<OperationObserver.BatchWatchItemResult> items
    ) {
        if (requested.isEmpty() || items == null || items.isEmpty()) {
            return;
        }
        Map<String, DaemonStateStore.WatchEntry> byRequestId = new LinkedHashMap<>();
        Map<String, DaemonStateStore.WatchEntry> byOperationKey = new LinkedHashMap<>();
        for (DaemonStateStore.WatchEntry w : requested) {
            if (w.requestId() != null && !w.requestId().isBlank()) {
                byRequestId.putIfAbsent(w.requestId(), w);
            }
            if (w.operationKey() != null && !w.operationKey().isBlank()) {
                byOperationKey.putIfAbsent(w.operationKey(), w);
            }
        }
        for (OperationObserver.BatchWatchItemResult item : items) {
            if (item == null) {
                continue;
            }
            DaemonStateStore.WatchEntry watch = null;
            String itemId = item.id();
            boolean hasItemId = itemId != null && !itemId.isBlank();
            String itemKey = item.operationKey();
            boolean hasItemKey = itemKey != null && !itemKey.isBlank();
            if (hasItemId) {
                watch = byRequestId.get(itemId);
            }
            if (watch == null && hasItemKey) {
                watch = byOperationKey.get(itemKey);
            }
            if (watch == null) {
                continue;
            }
            long version = item.version() != null ? item.version() : watch.lastSeenVersion();
            if (item.status() == BatchWatchItemStatus.CHANGED && item.operation() != null) {
                handleObservedOperation(routeName, watch, item.operation(), version);
            } else if (item.status() == BatchWatchItemStatus.UNCHANGED) {
                store.updateWatchProgress(
                    watch.watchId(),
                    hasItemId ? itemId : watch.requestId(),
                    hasItemKey ? itemKey : watch.operationKey(),
                    watch.target(),
                    version,
                    WatchState.ACTIVE
                );
            }
        }
    }

    private RoutePollOutcome pollSingleLegacy(
        String routeName,
        URI origin,
        String authHeader,
        OperationObserver routeObserver,
        DaemonStateStore.WatchEntry watch,
        long waitMs
    ) {
        try {
            OperationObserver.ObservedOperation obs = watch.requestId() != null && !watch.requestId().isBlank()
                ? routeObserver.observeById(origin, authHeader, watch.requestId(), waitMs)
                : routeObserver.observeByKey(origin, authHeader, watch.operationKey(), waitMs);
            handleObservedOperation(routeName, watch, obs, watch.lastSeenVersion() + 1L);
            return RoutePollOutcome.OK;
        } catch (OperationObserver.OperationObserveException ex) {
            if (isAuthOrAccessFailure(ex)) {
                return RoutePollOutcome.AUTH_OR_CONFIG_FAILURE;
            }
            if (!ex.retryable() && ex.statusCode() != 404 && ex.statusCode() != 409) {
                store.updateWatchProgress(watch.watchId(), watch.requestId(), watch.operationKey(), watch.target(), watch.lastSeenVersion(), WatchState.ABANDONED);
                return RoutePollOutcome.OK;
            }
            return RoutePollOutcome.TRANSIENT_FAILURE;
        }
    }

    private void handleObservedOperation(
        String routeName,
        DaemonStateStore.WatchEntry watch,
        OperationObserver.ObservedOperation obs,
        long version
    ) {
        OperationState observedState = terminalStates.parseWire(obs.state());
        boolean isTerminal = terminalStates.isTerminal(observedState);
        WatchState nextStatus = isTerminal && observedState != OperationState.UNKNOWN
            ? WatchState.TERMINAL_RECORDED
            : WatchState.ACTIVE;
        DaemonStateStore.WatchEntry updated = store.updateWatchProgress(
            watch.watchId(), obs.id(), obs.operationKey(), obs.targetId(), version, nextStatus
        );
        if (!isTerminal) {
            return;
        }
        String outcome = observedState.name();
        int exitCode = obs.exitCode() != null
            ? obs.exitCode()
            : (observedState == OperationState.COMPLETED && !Boolean.TRUE.equals(obs.failed()) ? 0 : -1);
        DaemonStateStore.RecordOutcome recorded = store.recordTerminalNotice(
            routeName,
            watch.host(),
            watch.sessionId(),
            obs.id(),
            obs.operationKey() != null ? obs.operationKey() : (updated != null ? updated.operationKey() : watch.operationKey()),
            obs.targetId() != null ? obs.targetId() : watch.target(),
            outcome,
            exitCode
        );
        if (recorded.inserted()) {
            mirrorToLegacyInbox(recorded.notice());
            dispatchHostWakeIfDaemonOwned(recorded.notice());
        }
    }

    private void mirrorToLegacyInbox(DaemonStateStore.NoticeEntry entry) {
        if (legacyInboxMirror == null) {
            return;
        }
        try {
            legacyInboxMirror.record(new CompletionNotice(
                entry.receipt(),
                entry.claim(),
                entry.host(),
                entry.sessionId(),
                entry.requestId(),
                entry.operationKey(),
                entry.target(),
                entry.outcome(),
                entry.exitCode(),
                entry.terminal(),
                entry.createdAt(),
                entry.ackedAt()
            ));
        } catch (RuntimeException ex) {
            // Best-effort mirror for backward compatibility with older hooks.
            LOG.debug("Best-effort legacy inbox mirror failed for receipt {}", entry.receipt(), ex);
        }
    }

    private void dispatchHostWakeIfDaemonOwned(DaemonStateStore.NoticeEntry notice) {
        HostKind host = HostKind.requireWireValue(notice.host(), "Unsupported host");
        switch (host) {
            case CLAUDE_CODE -> store.reportWakeResult(notice.receipt(), WakeState.DEFERRED, "CLAUDE_NATIVE_HOOK_WAITING")
                .ifPresent(this::recordLastWakeStatus);
            case CODEX -> drainPendingCodexWakes();
            case ANTIGRAVITY -> {
                // Pattern S1 Sidecar relay claims Antigravity wakes over local IPC via claim_wake.
            }
        }
    }

    void drainPendingCodexWakes() {
        while (running.get()) {
            Optional<DaemonStateStore.NoticeEntry> claimed = store.claimNextWake(HostKind.CODEX, CODEX_LEASE_MS);
            if (claimed.isEmpty()) {
                return;
            }
            DaemonStateStore.NoticeEntry target = claimed.orElseThrow();
            try {
                executor.execute(() -> executeCodexWake(target));
            } catch (RuntimeException ex) {
                store.releaseWakeLease(target.receipt(), CODEX_RETRY_DELAY_MS, "EXECUTOR_REJECTED");
                LOG.warn("Failed scheduling Codex wake for receipt '{}'; released lease for retry", target.receipt(), ex);
                return;
            }
        }
    }

    void executeCodexWake(DaemonStateStore.NoticeEntry target) {
        CompletionWaker.WakeResult res;
        try {
            res = waker.wake(HostKind.CODEX, target.sessionId(), target.receipt(), null);
        } catch (Throwable err) {
            try {
                store.releaseWakeLease(target.receipt(), 500L, err.getClass().getSimpleName());
            } catch (Throwable releaseErr) {
                err.addSuppressed(releaseErr);
            }
            throw err;
        }
        if (res.state() == WakeOutcome.UNKNOWN && target.wakeAttempts() < MAX_TRANSIENT_WAKE_ATTEMPTS) {
            store.releaseWakeLease(target.receipt(), CODEX_RETRY_DELAY_MS, res.reasonCode());
            return;
        }
        WakeState mapped = switch (res.state()) {
            case REQUESTED -> WakeState.REQUESTED;
            case UNAVAILABLE -> WakeState.UNAVAILABLE;
            case DEFERRED, UNKNOWN -> WakeState.FAILED;
        };
        store.reportWakeResult(target.receipt(), mapped, res.reasonCode())
            .ifPresent(this::recordLastWakeStatus);
    }

    private Map<String, Object> handleIpc(JsonNode req) {
        String rawCommand = req.path("command").asString("");
        // Static-trust enforcement: reject dynamic origin, token, or executable overrides over local IPC.
        if (req.has("origin") || req.has("tokenFile") || req.has("tokenEnv") || req.has("cloudflared") || req.has("wakeExecutable")) {
            throw new IllegalArgumentException("Dynamic origin, token, or executable parameters are forbidden over local IPC");
        }
        DaemonIpcCommand command = DaemonIpcCommand.requireWireValue(rawCommand);
        return switch (command) {
            case STATUS -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("pid", ProcessHandle.current().pid());
                out.put("transport", ipcServer.transport());
                out.put("activeWatches", store.activeWatches().size());
                out.put("currentSeq", store.currentSeq());
                out.put("sidecarRelayConnected", isSidecarRelayConnected());
                yield out;
            }
            case REGISTER_WATCH -> {
                String routeName = req.path("routeName").asString("default");
                if (resolveStaticRoute(routeName) == null) {
                    throw new IllegalArgumentException("Unknown static watch route: " + routeName);
                }
                DaemonStateStore.WatchEntry watch = store.registerWatch(
                    routeName,
                    req.path("host").asString(""),
                    req.path("sessionId").asString(""),
                    req.path("requestId").asString(null),
                    req.path("operationKey").asString(null),
                    req.path("target").asString(null)
                );
                signalPollLoop();
                yield Map.of("ok", true, "watchId", watch.watchId(), "routeName", watch.routeName(), "status", watch.status());
            }
            case LIST_PENDING -> {
                String host = req.path("host").asString("");
                String sessionId = req.path("sessionId").asString("");
                long afterSeq = req.path("afterSeq").asLong(0L);
                List<DaemonStateStore.NoticeEntry> items = store.listPending(host, sessionId, afterSeq);
                yield Map.of("ok", true, "currentSeq", store.currentSeq(), "pending", items);
            }
            case WAIT_NEXT -> {
                String host = req.path("host").asString("");
                String sessionId = req.path("sessionId").asString("");
                long afterSeq = req.path("afterSeq").asLong(0L);
                long timeoutMs = Math.clamp(req.path("timeoutMs").asLong(25_000L), 0L, 60_000L);
                List<DaemonStateStore.NoticeEntry> items = store.waitForPendingAfter(host, sessionId, afterSeq, timeoutMs);
                yield Map.of("ok", true, "currentSeq", store.currentSeq(), "pending", items);
            }
            case HAS_ACTIVE_WATCHES -> {
                String host = req.path("host").asString("");
                String sessionId = req.path("sessionId").asString("");
                yield Map.of("ok", true, "active", store.hasActiveWatchesForSession(host, sessionId));
            }
            case ACK -> {
                DaemonStateStore.NoticeEntry acked = store.ack(
                    req.path("host").asString(""),
                    req.path("sessionId").asString(""),
                    req.path("receipt").asString(""),
                    req.path("claim").asString("")
                );
                yield Map.of("ok", true, "receipt", acked.receipt(), "ackedAt", acked.ackedAt());
            }
            case CLAIM_WAKE -> {
                HostKind host = HostKind.requireWireValue(req.path("host").asString(""), "Unsupported host");
                if (host == HostKind.ANTIGRAVITY) {
                    lastSidecarHeartbeat.set(clock.instant());
                }
                long leaseMs = req.path("leaseMs").asLong(8_000L);
                long waitMs = Math.clamp(req.path("waitMs").asLong(0L), 0L, 25_000L);
                Optional<DaemonStateStore.NoticeEntry> claimed = store.claimNextWake(host, leaseMs, waitMs);
                if (host == HostKind.ANTIGRAVITY) {
                    lastSidecarHeartbeat.set(clock.instant());
                }
                if (claimed.isEmpty()) {
                    yield Map.of("ok", true, "hasNotice", false);
                }
                DaemonStateStore.NoticeEntry n = claimed.orElseThrow();
                yield Map.of(
                    "ok", true,
                    "hasNotice", true,
                    "receipt", n.receipt(),
                    "sessionId", n.sessionId(),
                    "host", n.host(),
                    "routeName", n.routeName(),
                    "requestId", n.requestId(),
                    "outcome", n.outcome(),
                    "wakeAttempts", n.wakeAttempts()
                );
            }
            case RELEASE_WAKE -> {
                String receipt = req.path("receipt").asString("");
                long retryAfterMs = req.path("retryAfterMs").asLong(1_000L);
                String reason = req.path("reason").asString(null);
                store.releaseWakeLease(receipt, retryAfterMs, reason);
                yield Map.of("ok", true);
            }
            case REPORT_WAKE -> {
                String receipt = req.path("receipt").asString("");
                WakeState state = WakeState.requireReportableWireValue(req.path("wakeState").asString(""));
                String reason = req.path("reason").asString(null);
                store.reportWakeResult(receipt, state, reason)
                    .ifPresent(this::recordLastWakeStatus);
                yield Map.of("ok", true);
            }
            case SIDECAR_HEARTBEAT -> {
                lastSidecarHeartbeat.set(clock.instant());
                yield Map.of("ok", true, "sidecarRelayConnected", true);
            }
            case SHUTDOWN -> {
                running.set(false);
                store.beginShutdown();
                signalPollLoop();
                shutdownLatch.countDown();
                scheduleAsyncShutdownClose();
                yield Map.of("ok", true, "stopping", true, "pid", ProcessHandle.current().pid());
            }
        };
    }

    private WatchRouteConfig.Route resolveStaticRoute(String routeName) {
        if (routeConfig == null || routeConfig.routes().isEmpty()) {
            return null;
        }
        Optional<WatchRouteConfig.Route> exact = routeConfig.findByName(routeName);
        if (exact.isPresent()) {
            return exact.orElseThrow();
        }
        if ("default".equalsIgnoreCase(routeName) && routeConfig.routes().size() == 1) {
            WatchRouteConfig.Route sole = routeConfig.routes().getFirst();
            if (sole.servers().isEmpty() && sole.tools().isEmpty()) {
                return sole;
            }
        }
        return null;
    }

    private void recordLastWakeStatus(DaemonStateStore.NoticeEntry entry) {
        try {
            Path statusFile = stateDir.resolve("watchers").resolve("last-wake.json");
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("recordedAt", clock.instant().toString());
            record.put("host", entry.host());
            record.put("sessionId", entry.sessionId());
            record.put("requestId", entry.requestId());
            WakeOutcome normalizedState = WakeState.fromWireValue(entry.wakeState())
                .map(WakeState::toWakeOutcome)
                .orElse(WakeOutcome.UNKNOWN);
            record.put("state", normalizedState.wireValue());
            if (entry.wakeReason() != null && !entry.wakeReason().isBlank()) {
                record.put("reasonCode", entry.wakeReason());
            }
            fs.writeAtomicFsync(statusFile, jsonMapper.writeValueAsString(record) + "\n");
        } catch (RuntimeException ex) {
            // Non-fatal diagnostic status write; never abort daemon processing.
            LOG.debug("Failed writing diagnostic last-wake status for receipt {}", entry.receipt(), ex);
        }
    }

    private String resolveRouteToken(WatchRouteConfig.Route route) {
        boolean hasTokenFile = route.tokenFile() != null && !route.tokenFile().isBlank();
        boolean hasTokenEnv = route.tokenEnv() != null && !route.tokenEnv().isBlank();
        boolean hasExplicitTokenSource = hasTokenFile || hasTokenEnv;
        if (hasTokenFile) {
            try {
                Path p = fs.validateSafePath(route.tokenFile());
                String raw = BearerTokens.stripTrailingLineEndings(fs.readBoundedUtf8File(p, SafeFilesystem.MAX_TOKEN_FILE_BYTES));
                if (!raw.isBlank()) {
                    return validateRouteTokenOrWarn(route.name(), raw);
                }
            } catch (IllegalArgumentException | UncheckedIOException ex) {
                LOG.warn(
                    "Ignoring unsafe or unreadable token file for route '{}' ({})",
                    route.name(),
                    ex.getClass().getSimpleName()
                );
                return null;
            }
        }
        if (hasTokenEnv) {
            String resolved = resolveTokenFromEnv(route.name(), route.tokenEnv());
            if (resolved != null) {
                return resolved;
            }
        }
        if (hasExplicitTokenSource) {
            // Never fall back to global tokens when a route pins its own tokenFile/tokenEnv
            // to prevent cross-origin credential leakage.
            return null;
        }
        String devToken = environment.getProperty("OPERMAND_DEVICE_TOKEN");
        if (devToken != null && !devToken.isBlank()) {
            return validateRouteTokenOrWarn(route.name(), devToken);
        }
        String legacyDevToken = environment.getProperty("BRIDGE_DEVICE_TOKEN");
        return legacyDevToken != null && !legacyDevToken.isBlank()
            ? validateRouteTokenOrWarn(route.name(), legacyDevToken)
            : null;
    }

    String resolveTokenFromEnv(String routeName, String tokenEnv) {
        if (tokenEnv == null || tokenEnv.isBlank()) {
            return null;
        }
        if (!ClientEnvPolicy.defaultPolicy().isAllowedTokenEnvKey(tokenEnv)) {
            LOG.warn("Ignoring disallowed token environment variable for route '{}'", routeName);
            return null;
        }
        String envVal = environment.getProperty(tokenEnv);
        if (envVal != null && !envVal.isBlank()) {
            return validateRouteTokenOrWarn(routeName, envVal);
        }
        return null;
    }

    private static String validateRouteTokenOrWarn(String routeName, String candidate) {
        try {
            return BearerTokens.requireValidToken(candidate);
        } catch (IllegalArgumentException ex) {
            LOG.warn("Ignoring invalid authentication token for route '{}' (contains disallowed characters)", routeName);
            return null;
        }
    }

    private boolean isExpired(DaemonStateStore.WatchEntry w) {
        return isExpired(w.expiresAt(), clock.instant(), w.watchId());
    }

    static boolean isExpired(String expiresAt, Instant now, String watchId) {
        if (expiresAt == null || expiresAt.isBlank()) {
            return false;
        }
        try {
            return !Instant.parse(expiresAt).isAfter(now);
        } catch (DateTimeParseException ex) {
            LOG.warn("Treating watch {} with unparseable expiry as expired", watchId);
            return true;
        }
    }

    private void signalPollLoop() {
        synchronized (pollSignal) {
            pollSignal.notifyAll();
        }
    }

    private void awaitSignal(long millis) {
        if (millis <= 0L) {
            return;
        }
        synchronized (pollSignal) {
            if (!running.get()) {
                return;
            }
            try {
                pollSignal.wait(millis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Blocks until shutdown (for CLI {@code opermand-client daemon}). */
    public void awaitShutdown(CountDownLatch stopLatch) {
        try {
            while (stopLatch.getCount() > 0L) {
                if (shutdownLatch.await(50L, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void scheduleAsyncShutdownClose() {
        if (!asyncCloseScheduled.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            if (asyncCloseDelayMs > 0L) {
                try {
                    if (!closeDelayLatch.await(asyncCloseDelayMs, TimeUnit.MILLISECONDS)) {
                        LOG.debug("Async shutdown close delay elapsed before explicit close");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                close();
            } catch (IOException ex) {
                LOG.warn("Async daemon shutdown close failed", ex);
            }
        });
    }

    @Override
    public synchronized void close() throws IOException {
        running.set(false);
        store.beginShutdown();
        closeDelayLatch.countDown();
        shutdownLatch.countDown();
        signalPollLoop();
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (!watchLoopDone.await(2L, TimeUnit.SECONDS)) {
                LOG.warn("Daemon watch loop did not terminate within 2s during close");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        closeResources(ipcServer, store);
    }

    static void closeResources(Closeable primary, Closeable secondary) throws IOException {
        IOException first = null;
        try {
            primary.close();
        } catch (IOException ex) {
            first = ex;
        }
        try {
            secondary.close();
        } catch (IOException ex) {
            if (first == null) {
                first = ex;
            } else {
                first.addSuppressed(ex);
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
