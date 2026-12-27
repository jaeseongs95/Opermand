package io.github.jaeseongs95.opermand.client.daemon;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.TerminalOperationStates;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JDK single-writer durable store for the resident {@code opermand-client} daemon.
 *
 * <p>Holds an OS-kernel {@link FileLock} on {@code daemon.lock} for its entire lifetime (eliminating
 * PID-file TOCTOU and OS PID-reuse hazards), appends CRC32C-checksummed records with {@code force(true)}
 * fsync to {@code state.<gen>.wal}, and compacts into generation-numbered snapshots {@code state.<gen>.snap}.
 */
public final class DaemonStateStore implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(DaemonStateStore.class);
    private static final int COMPACT_AFTER_WAL_RECORDS = 200;
    private static final int MAX_WAL_RECORD_BYTES = 262_144;
    private static final int MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024;
    static final int MAX_RETAINED_NOTICES = 4_096;
    static final int MAX_RETAINED_WATCHES = 2_048;
    private static final long ACKED_RETENTION_SECONDS = 7L * 24L * 3600L;
    private static final long DEFAULT_WATCH_TTL_SECONDS = 24L * 3600L;

    private static final Pattern SNAP_PATTERN = Pattern.compile("^state\\.(\\d+)\\.snap$");
    private static final Pattern HEX48 = io.github.jaeseongs95.opermand.client.ClientHttpSupport.HEX48_PATTERN;
    private static final Pattern OP_KEY_PATTERN = io.github.jaeseongs95.opermand.client.ClientHttpSupport.OPERATION_KEY_PATTERN;
    private static final Pattern TARGET_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");
    private static final Pattern ROUTE_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");
    private static final Pattern SESSION_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    private final Path stateDir;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final SafeFilesystem fs;
    private final Object monitor = new Object();

    private final FileChannel lockChannel;
    private final FileLock daemonLock;

    private long generation;
    private FileChannel walChannel;
    private int walRecordsSinceSnapshot;
    private long nextSeq;
    private boolean closed;
    private int maxRetainedNotices = MAX_RETAINED_NOTICES;
    private int maxRetainedWatches = MAX_RETAINED_WATCHES;
    private int maxSnapshotBytes = MAX_SNAPSHOT_BYTES;

    private final Map<String, WatchEntry> watchesById = new LinkedHashMap<>();
    private final Map<String, NoticeEntry> noticesByReceipt = new LinkedHashMap<>();
    private final Map<String, String> naturalNoticeKeyToReceipt = new LinkedHashMap<>();

    private DaemonStateStore(
        Path stateDir,
        JsonMapper jsonMapper,
        Clock clock,
        SafeFilesystem fs,
        FileChannel lockChannel,
        FileLock daemonLock
    ) throws IOException {
        this.stateDir = stateDir;
        this.jsonMapper = io.github.jaeseongs95.opermand.client.ClientHttpSupport.strictJsonMapper(jsonMapper);
        this.clock = clock;
        this.fs = fs;
        this.lockChannel = lockChannel;
        this.daemonLock = daemonLock;
        try {
            recover();
        } catch (IOException | RuntimeException | Error ex) {
            closeQuietly(this.walChannel, ex);
            this.walChannel = null;
            throw ex;
        }
    }

    /** Test seam allowing deterministic simulation of partial WAL write I/O failures. */
    void wrapWalChannelForTest(java.util.function.UnaryOperator<FileChannel> wrapper) {
        synchronized (monitor) {
            this.walChannel = wrapper.apply(this.walChannel);
        }
    }

    /** Test seam allowing fast verification of entry-count and byte-budget compaction bounds. */
    void setCompactionLimitsForTest(int maxNotices, int maxWatches, int maxSnapBytes) {
        synchronized (monitor) {
            this.maxRetainedNotices = Math.max(1, maxNotices);
            this.maxRetainedWatches = Math.max(1, maxWatches);
            this.maxSnapshotBytes = Math.max(128, maxSnapBytes);
        }
    }

    /**
     * Attempts to acquire the exclusive OS-held {@code daemon.lock} and open the durable store.
     * Returns {@link Optional#empty()} if another resident daemon instance already holds the lock.
     */
    public static Optional<DaemonStateStore> tryOpen(Path stateDir, JsonMapper jsonMapper, Clock clock, SafeFilesystem fs) {
        Objects.requireNonNull(stateDir, "stateDir");
        Objects.requireNonNull(jsonMapper, "jsonMapper");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(fs, "fs");
        Path dir = fs.ensureOwnerDirectory(stateDir);
        Path lockFile = dir.resolve("daemon.lock");
        fs.rejectReparsePoint(lockFile, false);
        FileChannel ch = null;
        FileLock lock = null;
        try {
            ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            fs.applyOwnerFilePermissions(lockFile);
            try {
                lock = ch.tryLock();
            } catch (OverlappingFileLockException ex) {
                ch.close();
                return Optional.empty();
            }
            if (lock == null) {
                ch.close();
                return Optional.empty();
            }
            return Optional.of(new DaemonStateStore(dir, jsonMapper, clock, fs, ch, lock));
        } catch (IOException ex) {
            closeQuietly(lock, ex);
            closeQuietly(ch, ex);
            throw new UncheckedIOException("Failed opening daemon state store in " + dir, ex);
        } catch (RuntimeException | Error ex) {
            closeQuietly(lock, ex);
            closeQuietly(ch, ex);
            throw ex;
        }
    }

    static void closeQuietly(AutoCloseable resource, Throwable primary) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception ex) {
                primary.addSuppressed(ex);
            }
        }
    }

    /** Registers or coalesces a durable watch for {@code (routeName, host, sessionId, requestId|operationKey)}. */
    public WatchEntry registerWatch(
        String routeName,
        String host,
        String sessionId,
        String requestId,
        String operationKey,
        String target
    ) {
        validateHost(host);
        validateSessionId(sessionId);
        String normRoute = normalizeRouteName(routeName);
        String normId = normalizeOptionalHex48(requestId);
        String normKey = normalizeOptionalOperationKey(operationKey);
        if (normId == null && normKey == null) {
            throw new IllegalArgumentException("Either requestId or operationKey is required");
        }
        String normTarget = normalizeOptionalTarget(target);
        synchronized (monitor) {
            if (closed) {
                throw new IllegalStateException("DaemonStateStore is closed");
            }
            WatchEntry existing = findMatchingWatchLocked(normRoute, host, sessionId, normId, normKey);
            Instant now = clock.instant();
            if (existing != null) {
                String mergedId = existing.requestId() != null ? existing.requestId() : normId;
                String mergedKey = existing.operationKey() != null ? existing.operationKey() : normKey;
                String mergedTarget = existing.target() != null ? existing.target() : normTarget;
                if (Objects.equals(mergedId, existing.requestId())
                    && Objects.equals(mergedKey, existing.operationKey())
                    && Objects.equals(mergedTarget, existing.target())) {
                    return existing;
                }
                WatchEntry updated = new WatchEntry(
                    existing.watchId(), existing.routeName(), existing.host(), existing.sessionId(),
                    mergedId, mergedKey, mergedTarget, existing.lastSeenVersion(), existing.status(),
                    existing.createdAt(), now.toString(), existing.expiresAt()
                );
                applyAndPersistLocked(DaemonWalOp.UPSERT_WATCH, updated);
                return updated;
            }
            WatchEntry created = new WatchEntry(
                UUID.randomUUID().toString(),
                normRoute,
                host,
                sessionId,
                normId,
                normKey,
                normTarget,
                0L,
                WatchState.ACTIVE.wireValue(),
                now.toString(),
                now.toString(),
                now.plusSeconds(DEFAULT_WATCH_TTL_SECONDS).toString()
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_WATCH, created);
            return created;
        }
    }

    /** Updates observed {@code requestId}, {@code target}, {@code lastSeenVersion}, and status of a watch. */
    public WatchEntry updateWatchProgress(
        String watchId,
        String observedRequestId,
        String observedOperationKey,
        String observedTarget,
        long observedVersion,
        String nextStatus
    ) {
        WatchState parsedStatus = nextStatus == null ? null : WatchState.requireWireValue(nextStatus);
        return updateWatchProgress(watchId, observedRequestId, observedOperationKey, observedTarget, observedVersion, parsedStatus);
    }

    /** Updates observed {@code requestId}, {@code target}, {@code lastSeenVersion}, and typed status of a watch. */
    public WatchEntry updateWatchProgress(
        String watchId,
        String observedRequestId,
        String observedOperationKey,
        String observedTarget,
        long observedVersion,
        WatchState nextStatus
    ) {
        synchronized (monitor) {
            if (closed) {
                return null;
            }
            WatchEntry current = watchesById.get(watchId);
            if (current == null) {
                return null;
            }
            String mergedId = current.requestId() != null ? current.requestId() : normalizeOptionalHex48(observedRequestId);
            String mergedKey = current.operationKey() != null ? current.operationKey() : normalizeOptionalOperationKey(observedOperationKey);
            String mergedTarget = normalizeOptionalTarget(observedTarget) != null ? normalizeOptionalTarget(observedTarget) : current.target();
            long mergedVersion = Math.max(current.lastSeenVersion(), Math.max(0L, observedVersion));
            WatchEntry updated = new WatchEntry(
                current.watchId(),
                current.routeName(),
                current.host(),
                current.sessionId(),
                mergedId,
                mergedKey,
                mergedTarget,
                mergedVersion,
                nextStatus != null ? nextStatus.wireValue() : current.status(),
                current.createdAt(),
                clock.instant().toString(),
                current.expiresAt()
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_WATCH, updated);
            return updated;
        }
    }

    /** Returns all watches currently in {@code ACTIVE} status (including reconciled follow-up watches). */
    public List<WatchEntry> activeWatches() {
        synchronized (monitor) {
            return watchesById.values().stream()
                .filter(DaemonStateStore::isActiveWatch)
                .toList();
        }
    }

    public boolean hasActiveWatchesForSession(String host, String sessionId) {
        synchronized (monitor) {
            return watchesById.values().stream()
                .anyMatch(w -> isActiveWatch(w) && w.host().equals(host) && w.sessionId().equals(sessionId));
        }
    }

    /**
     * Records a terminal completion notice idempotently by natural key
     * {@code (host, sessionId, routeName, requestId, outcome)}.
     */
    public RecordOutcome recordTerminalNotice(
        String routeName,
        String host,
        String sessionId,
        String requestId,
        String operationKey,
        String target,
        String outcome,
        int exitCode
    ) {
        validateHost(host);
        validateSessionId(sessionId);
        String normRoute = normalizeRouteName(routeName);
        String normId = requireHex48(requestId);
        String normKey = normalizeOptionalOperationKey(operationKey);
        String normTarget = normalizeOptionalTarget(target);
        String normOutcome = requireTerminalOutcome(outcome);
        String naturalKey = naturalNoticeKey(host, sessionId, normRoute, normId, normOutcome);

        synchronized (monitor) {
            if (closed) {
                throw new IllegalStateException("DaemonStateStore is closed");
            }
            String existingReceipt = naturalNoticeKeyToReceipt.get(naturalKey);
            if (existingReceipt != null) {
                return new RecordOutcome(false, noticesByReceipt.get(existingReceipt));
            }
            long seq = ++nextSeq;
            NoticeEntry notice = new NoticeEntry(
                seq,
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                normRoute,
                host,
                sessionId,
                normId,
                normKey,
                normTarget,
                normOutcome,
                exitCode,
                true,
                clock.instant().toString(),
                WakeState.PENDING.wireValue(),
                null,
                0,
                null,
                null
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, notice);
            monitor.notifyAll();
            return new RecordOutcome(true, notice);
        }
    }

    /** Lists un-ACKed notices strictly scoped to {@code (host, sessionId)} with {@code seq > afterSeq}. */
    public List<NoticeEntry> listPending(String host, String sessionId, long afterSeq) {
        validateHost(host);
        validateSessionId(sessionId);
        synchronized (monitor) {
            return noticesByReceipt.values().stream()
                .filter(n -> n.ackedAt() == null
                    && n.host().equals(host)
                    && n.sessionId().equals(sessionId)
                    && n.seq() > afterSeq)
                .sorted(Comparator.comparingLong(NoticeEntry::seq))
                .toList();
        }
    }

    /** Returns the highest assigned monotonic sequence number across all notices. */
    public long currentSeq() {
        synchronized (monitor) {
            return nextSeq;
        }
    }

    /**
     * Blocks until at least one un-ACKed notice with {@code seq > afterSeq} exists for {@code (host, sessionId)}
     * or {@code timeoutMs} elapses.
     */
    public List<NoticeEntry> waitForPendingAfter(String host, String sessionId, long afterSeq, long timeoutMs) {
        validateHost(host);
        validateSessionId(sessionId);
        long boundedTimeoutMs = Math.max(0L, timeoutMs);
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        synchronized (monitor) {
            while (true) {
                List<NoticeEntry> ready = listPending(host, sessionId, afterSeq);
                if (!ready.isEmpty() || closed || (afterSeq > 0L && nextSeq < afterSeq)) {
                    return ready;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return List.of();
                }
                long remainingMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
                try {
                    monitor.wait(Math.min(remainingMs, 1_000L));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return listPending(host, sessionId, afterSeq);
                }
            }
        }
    }

    private static final int MAX_WAKE_ATTEMPTS = 4;

    /**
     * Atomically claims at most one pending wake notice for {@code host}, transitioning
     * {@code PENDING -> DISPATCHING} (or reclaiming an expired {@code DISPATCHING} lease) to prevent double-wakeups.
     */
    public Optional<NoticeEntry> claimNextWake(HostKind host, long leaseMs) {
        Objects.requireNonNull(host, "host");
        return claimNextWake(host, leaseMs, 0L);
    }

    public Optional<NoticeEntry> claimNextWake(String host, long leaseMs) {
        return claimNextWake(validateHost(host), leaseMs, 0L);
    }

    /**
     * Long-polling variant of {@link #claimNextWake(String, long)} that blocks up to {@code waitMs}
     * until a claimable notice becomes available (waking immediately on {@code recordTerminalNotice}
     * or {@code releaseWakeLease}).
     */
    public Optional<NoticeEntry> claimNextWake(String host, long leaseMs, long waitMs) {
        return claimNextWake(validateHost(host), leaseMs, waitMs);
    }

    public Optional<NoticeEntry> claimNextWake(HostKind host, long leaseMs, long waitMs) {
        Objects.requireNonNull(host, "host");
        String hostWire = host.wireValue();
        long clampedLeaseMs = Math.clamp(leaseMs, 1_000L, 120_000L);
        long clampedWaitMs = Math.clamp(waitMs, 0L, 60_000L);
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(clampedWaitMs);
        synchronized (monitor) {
            while (true) {
                if (closed) {
                    return Optional.empty();
                }
                Instant now = clock.instant();
                long nearestExpiryWaitMs = 1_000L;
                for (NoticeEntry n : noticesByReceipt.values()) {
                    if (n.ackedAt() != null || !n.host().equals(hostWire)) {
                        continue;
                    }
                    WakeState currentWakeState = WakeState.fromWireValue(n.wakeState()).orElse(null);
                    Instant leaseUntil = currentWakeState == WakeState.DISPATCHING
                        ? parseInstantOrNull(n.wakeLeaseUntil(), null)
                        : null;
                    boolean leaseExpired = leaseUntil == null || !leaseUntil.isAfter(now);
                    boolean claimable = currentWakeState == WakeState.PENDING
                        || (currentWakeState == WakeState.DISPATCHING && n.wakeAttempts() < MAX_WAKE_ATTEMPTS && leaseExpired);
                    if (claimable) {
                        NoticeEntry claimed = new NoticeEntry(
                            n.seq(), n.receipt(), n.claim(), n.routeName(), n.host(), n.sessionId(),
                            n.requestId(), n.operationKey(), n.target(), n.outcome(), n.exitCode(), n.terminal(),
                            n.createdAt(), WakeState.DISPATCHING.wireValue(), now.plusMillis(clampedLeaseMs).toString(),
                            n.wakeAttempts() + 1, n.wakeReason(), null
                        );
                        applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, claimed);
                        return Optional.of(claimed);
                    }
                    if (currentWakeState == WakeState.DISPATCHING
                        && n.wakeAttempts() < MAX_WAKE_ATTEMPTS) {
                        long untilMs = Math.max(1L, leaseUntil.toEpochMilli() - now.toEpochMilli());
                        nearestExpiryWaitMs = Math.min(nearestExpiryWaitMs, untilMs);
                    }
                }
                if (clampedWaitMs == 0L) {
                    return Optional.empty();
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return Optional.empty();
                }
                long remainingMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
                try {
                    monitor.wait(Math.min(remainingMs, nearestExpiryWaitMs));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
    }

    /**
     * Releases or shortens an active {@code DISPATCHING} lease on transient error/crash recovery so a healthy
     * relay can retry after {@code retryAfterMs} without waiting out the full lease duration.
     */
    public Optional<NoticeEntry> releaseWakeLease(String receipt, long retryAfterMs, String reason) {
        Objects.requireNonNull(receipt, "receipt");
        long boundedDelayMs = Math.clamp(retryAfterMs, 0L, 30_000L);
        synchronized (monitor) {
            if (closed) {
                return Optional.empty();
            }
            NoticeEntry current = noticesByReceipt.get(receipt);
            if (current == null || current.ackedAt() != null
                || WakeState.fromWireValue(current.wakeState()).orElse(null) != WakeState.DISPATCHING) {
                return Optional.empty();
            }
            if (current.wakeAttempts() >= MAX_WAKE_ATTEMPTS) {
                NoticeEntry exhausted = new NoticeEntry(
                    current.seq(), current.receipt(), current.claim(), current.routeName(), current.host(), current.sessionId(),
                    current.requestId(), current.operationKey(), current.target(), current.outcome(), current.exitCode(), current.terminal(),
                    current.createdAt(), WakeState.FAILED.wireValue(), null, current.wakeAttempts(), reason, null
                );
                applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, exhausted);
                return Optional.of(exhausted);
            }
            Instant retryAt = clock.instant().plusMillis(boundedDelayMs);
            WakeState nextState = boundedDelayMs == 0L ? WakeState.PENDING : WakeState.DISPATCHING;
            String nextLease = boundedDelayMs == 0L ? null : retryAt.toString();
            NoticeEntry updated = new NoticeEntry(
                current.seq(), current.receipt(), current.claim(), current.routeName(), current.host(), current.sessionId(),
                current.requestId(), current.operationKey(), current.target(), current.outcome(), current.exitCode(), current.terminal(),
                current.createdAt(), nextState.wireValue(), nextLease, current.wakeAttempts(), reason, null
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, updated);
            monitor.notifyAll();
            return Optional.of(updated);
        }
    }

    /** Records final wake dispatch result ({@code REQUESTED | DEFERRED | UNAVAILABLE | FAILED}) for {@code receipt}. */
    public Optional<NoticeEntry> reportWakeResult(String receipt, String wakeState, String reason) {
        return reportWakeResult(receipt, WakeState.requireReportableWireValue(wakeState), reason);
    }

    /** Records final typed wake dispatch result for {@code receipt}. */
    public Optional<NoticeEntry> reportWakeResult(String receipt, WakeState wakeState, String reason) {
        Objects.requireNonNull(receipt, "receipt");
        if (wakeState == null || !wakeState.isReportable()) {
            throw new IllegalArgumentException("Unsupported wakeState: " + wakeState);
        }
        synchronized (monitor) {
            if (closed) {
                return Optional.empty();
            }
            NoticeEntry current = noticesByReceipt.get(receipt);
            if (current == null) {
                return Optional.empty();
            }
            NoticeEntry updated = new NoticeEntry(
                current.seq(), current.receipt(), current.claim(), current.routeName(), current.host(), current.sessionId(),
                current.requestId(), current.operationKey(), current.target(), current.outcome(), current.exitCode(), current.terminal(),
                current.createdAt(), wakeState.wireValue(), null, current.wakeAttempts(), reason, current.ackedAt()
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, updated);
            return Optional.of(updated);
        }
    }

    /** Explicitly acknowledges a pending notice after host verification of {@code (host, sessionId, receipt, claim)}. */
    public NoticeEntry ack(String host, String sessionId, String receipt, String claim) {
        validateHost(host);
        validateSessionId(sessionId);
        if (receipt == null || receipt.isBlank() || claim == null || claim.isBlank()) {
            throw new IllegalArgumentException("receipt and claim are required for ack");
        }
        synchronized (monitor) {
            if (closed) {
                throw new IllegalStateException("DaemonStateStore is closed");
            }
            NoticeEntry current = noticesByReceipt.get(receipt);
            if (current == null) {
                throw new IllegalArgumentException("Receipt not found: " + receipt);
            }
            if (!current.host().equals(host) || !current.sessionId().equals(sessionId)) {
                throw new IllegalArgumentException("ACK rejected: host or session does not match receipt " + receipt);
            }
            if (!current.claim().equals(claim)) {
                throw new IllegalArgumentException("ACK rejected: stale or mismatched claim for receipt " + receipt);
            }
            if (current.ackedAt() != null) {
                return current;
            }
            NoticeEntry acked = new NoticeEntry(
                current.seq(), current.receipt(), current.claim(), current.routeName(), current.host(), current.sessionId(),
                current.requestId(), current.operationKey(), current.target(), current.outcome(), current.exitCode(), current.terminal(),
                current.createdAt(), current.wakeState(), null, current.wakeAttempts(), current.wakeReason(), clock.instant().toString()
            );
            applyAndPersistLocked(DaemonWalOp.UPSERT_NOTICE, acked);
            return acked;
        }
    }

    /** Forces compaction into a new generation snapshot {@code state.<gen+1>.snap} and prunes expired ACKed notices. */
    public void compactNow() {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            compactLocked();
        }
    }

    /** Signals shutdown so any blocked long-poll callers wake immediately before IPC/lock teardown completes. */
    void beginShutdown() {
        synchronized (monitor) {
            closed = true;
            monitor.notifyAll();
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (monitor) {
            closed = true;
            monitor.notifyAll();
            FileChannel wal = walChannel;
            walChannel = null;
            FileLock lock = daemonLock;
            Closeable lockRelease = lock == null ? null : () -> {
                if (lock.isValid()) {
                    lock.release();
                }
            };
            closeHandles(wal, lockRelease, lockChannel);
        }
    }

    static void closeHandles(Closeable walChannel, Closeable lockRelease, Closeable lockChannel) throws IOException {
        IOException first = null;
        if (walChannel != null) {
            try {
                walChannel.close();
            } catch (IOException ex) {
                first = ex;
            }
        }
        if (lockRelease != null) {
            try {
                lockRelease.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                } else {
                    first.addSuppressed(ex);
                }
            }
        }
        if (lockChannel != null) {
            try {
                lockChannel.close();
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                } else {
                    first.addSuppressed(ex);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private void recover() throws IOException {
        long latestGen = findLatestSnapshotGeneration();
        if (latestGen > 0L) {
            Path snapPath = stateDir.resolve("state." + latestGen + ".snap");
            if (isSnapshotRegularFileOrMissing(snapPath)) {
                loadSnapshot(snapPath);
            }
            this.generation = latestGen;
        } else {
            this.generation = 1L;
        }
        Path walPath = stateDir.resolve("state." + generation + ".wal");
        fs.rejectReparsePoint(walPath, false);
        this.walChannel = FileChannel.open(walPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        fs.applyOwnerFilePermissions(walPath);
        replayAndTruncateTornWal(this.walChannel);
    }

    private boolean isSnapshotRegularFileOrMissing(Path snapPath) throws IOException {
        fs.validatePathSyntax(snapPath);
        try {
            BasicFileAttributes attrs = Files.readAttributes(snapPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) {
                throw new IllegalStateException("Daemon snapshot path is not a safe regular file: " + snapPath);
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    private long findLatestSnapshotGeneration() throws IOException {
        long maxGen = 0L;
        try (Stream<Path> files = Files.list(stateDir)) {
            for (Path p : files.toList()) {
                Matcher m = SNAP_PATTERN.matcher(p.getFileName().toString());
                if (m.matches()) {
                    try {
                        String digits = m.group(1);
                        long gen = Long.parseLong(digits);
                        if (!Long.toString(gen).equals(digits)) {
                            continue;
                        }
                        if (gen > maxGen) {
                            maxGen = gen;
                        }
                    } catch (NumberFormatException ex) {
                        LOG.warn("Ignoring snapshot file with out-of-range generation number");
                    }
                }
            }
        }
        return maxGen;
    }

    private void loadSnapshot(Path snapPath) {
        String raw = fs.readBoundedUtf8File(snapPath, MAX_SNAPSHOT_BYTES);
        if (raw.isBlank()) {
            return;
        }
        JsonNode root = jsonMapper.readTree(raw);
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("Daemon snapshot root must be a JSON object");
        }
        this.nextSeq = Math.max(this.nextSeq, root.path("nextSeq").asLong(0L));
        JsonNode watchesNode = root.get("watches");
        if (watchesNode != null) {
            if (!watchesNode.isArray()) {
                throw new IllegalStateException("Daemon snapshot 'watches' must be a JSON array");
            }
            for (JsonNode n : watchesNode) {
                if (n == null || !n.isObject()) {
                    throw new IllegalStateException("Daemon snapshot watch entry must be a JSON object");
                }
                WatchEntry entry = jsonMapper.treeToValue(n, WatchEntry.class);
                validateDeserializedWatchEntry(entry, true);
                watchesById.put(entry.watchId(), entry);
            }
        }
        JsonNode noticesNode = root.get("notices");
        if (noticesNode != null) {
            if (!noticesNode.isArray()) {
                throw new IllegalStateException("Daemon snapshot 'notices' must be a JSON array");
            }
            for (JsonNode n : noticesNode) {
                if (n == null || !n.isObject()) {
                    throw new IllegalStateException("Daemon snapshot notice entry must be a JSON object");
                }
                NoticeEntry entry = jsonMapper.treeToValue(n, NoticeEntry.class);
                validateDeserializedNoticeEntry(entry, true);
                indexNotice(entry);
            }
        }
    }

    private void replayAndTruncateTornWal(FileChannel channel) throws IOException {
        long fileSize = channel.size();
        long validPos = 0L;
        ByteBuffer header = ByteBuffer.allocate(8);
        while (validPos + 8L <= fileSize) {
            header.clear();
            int readHeader = readFully(channel, header, validPos);
            if (readHeader < 8) {
                break;
            }
            header.flip();
            int len = header.getInt();
            int expectedCrc = header.getInt();
            if (len <= 0 || len > MAX_WAL_RECORD_BYTES || validPos + 8L + len > fileSize) {
                break;
            }
            ByteBuffer payloadBuf = ByteBuffer.allocate(len);
            int readPayload = readFully(channel, payloadBuf, validPos + 8L);
            if (readPayload < len) {
                break;
            }
            byte[] payloadBytes = payloadBuf.array();
            if (crc32c(payloadBytes) != expectedCrc) {
                break;
            }
            try {
                JsonNode recordNode = jsonMapper.readTree(SafeFilesystem.decodeStrictUtf8(payloadBytes, "daemon WAL record"));
                applyWalRecord(recordNode);
            } catch (JacksonException | IllegalArgumentException ex) {
                break;
            }
            validPos += 8L + len;
            walRecordsSinceSnapshot++;
        }
        if (validPos < fileSize) {
            channel.truncate(validPos);
            channel.force(true);
        }
        channel.position(validPos);
    }

    private void applyWalRecord(JsonNode recordNode) {
        Optional<DaemonWalOp> op = DaemonWalOp.fromWireValue(recordNode.path("op").asString(""));
        if (op.isEmpty()) {
            return;
        }
        JsonNode payload = recordNode.path("payload");
        if (payload == null || !payload.isObject()) {
            throw new IllegalArgumentException("WAL record payload must be a JSON object");
        }
        switch (op.orElseThrow()) {
            case UPSERT_WATCH -> {
                WatchEntry entry = jsonMapper.treeToValue(payload, WatchEntry.class);
                validateDeserializedWatchEntry(entry, false);
                watchesById.put(entry.watchId(), entry);
            }
            case UPSERT_NOTICE -> {
                NoticeEntry entry = jsonMapper.treeToValue(payload, NoticeEntry.class);
                validateDeserializedNoticeEntry(entry, false);
                indexNotice(entry);
            }
        }
    }

    private void applyAndPersistLocked(DaemonWalOp op, Object payload) {
        if (closed || walChannel == null) {
            throw new IllegalStateException("DaemonStateStore is closed");
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("op", op.wireValue());
        envelope.put("payload", payload);
        byte[] bytes = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_WAL_RECORD_BYTES) {
            throw new IllegalStateException("WAL record exceeds maximum size: " + bytes.length);
        }
        ByteBuffer frame = ByteBuffer.allocate(8 + bytes.length);
        frame.putInt(bytes.length);
        frame.putInt(crc32c(bytes));
        frame.put(bytes);
        frame.flip();
        try {
            long prePos = walChannel.position();
            try {
                while (frame.hasRemaining()) {
                    if (walChannel.write(frame) <= 0) {
                        throw new IOException("WAL file channel write made no progress");
                    }
                }
                walChannel.force(true);
            } catch (IOException ex) {
                try {
                    walChannel.truncate(prePos);
                    walChannel.position(prePos);
                } catch (IOException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
                throw ex;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed appending to daemon WAL", ex);
        }
        if (payload instanceof WatchEntry w) {
            watchesById.put(w.watchId(), w);
        } else if (payload instanceof NoticeEntry n) {
            indexNotice(n);
        }
        walRecordsSinceSnapshot++;
        if (walRecordsSinceSnapshot >= COMPACT_AFTER_WAL_RECORDS) {
            compactLocked();
        }
    }

    private void compactLocked() {
        Instant cutoff = clock.instant().minusSeconds(ACKED_RETENTION_SECONDS);
        noticesByReceipt.values().removeIf(n -> n.ackedAt() != null && parseInstantOrNull(n.ackedAt(), cutoff).isBefore(cutoff));
        watchesById.values().removeIf(w -> !isActiveWatch(w) && parseInstantOrNull(w.updatedAt(), cutoff).isBefore(cutoff));
        pruneNoticesToLimit(maxRetainedNotices);
        pruneWatchesToLimit(maxRetainedWatches);

        long nextGen = generation + 1L;
        Path nextWal = stateDir.resolve("state." + nextGen + ".wal");
        Path nextSnap = stateDir.resolve("state." + nextGen + ".snap");
        String snapJson = buildBoundedSnapshotJson(nextGen);

        long prevGen = generation;
        FileChannel nextChannel = null;
        boolean createdNextWal = false;
        boolean committed = false;
        try {
            fs.rejectReparsePoint(nextWal, false);
            createdNextWal = !Files.exists(nextWal, LinkOption.NOFOLLOW_LINKS);
            nextChannel = FileChannel.open(nextWal, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            fs.applyOwnerFilePermissions(nextWal);
            fs.writeAtomicFsync(nextSnap, snapJson);
            FileChannel previousChannel = walChannel;
            walChannel = nextChannel;
            nextChannel = null;
            generation = nextGen;
            walRecordsSinceSnapshot = 0;
            committed = true;
            if (previousChannel != null) {
                try {
                    previousChannel.close();
                } catch (IOException closeEx) {
                    LOG.warn("Failed closing previous daemon WAL generation {} after rotation to {}", prevGen, nextGen, closeEx);
                }
            }
            try {
                Files.deleteIfExists(stateDir.resolve("state." + prevGen + ".wal"));
            } catch (IOException deleteEx) {
                LOG.warn("Failed deleting previous daemon WAL generation {} after rotation to {}", prevGen, nextGen, deleteEx);
            }
            try {
                Files.deleteIfExists(stateDir.resolve("state." + prevGen + ".snap"));
            } catch (IOException deleteEx) {
                LOG.warn("Failed deleting previous daemon snapshot generation {} after rotation to {}", prevGen, nextGen, deleteEx);
            }
        } catch (IOException | RuntimeException | Error ex) {
            if (!committed) {
                if (nextChannel != null) {
                    try {
                        nextChannel.close();
                    } catch (IOException closeEx) {
                        ex.addSuppressed(closeEx);
                    }
                }
                if (createdNextWal) {
                    try {
                        Files.deleteIfExists(nextWal);
                    } catch (IOException deleteEx) {
                        ex.addSuppressed(deleteEx);
                    }
                }
            }
            if (ex instanceof IOException ioEx) {
                throw new UncheckedIOException("Failed rotating daemon WAL generation " + nextGen, ioEx);
            }
            if (ex instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw (Error) ex;
        }
    }

    private void pruneNoticesToLimit(int limit) {
        if (noticesByReceipt.size() <= limit) {
            return;
        }
        int toRemove = noticesByReceipt.size() - limit;
        toRemove = removeMatchingEntries(noticesByReceipt, toRemove, n -> n.ackedAt() != null);
        removeMatchingEntries(noticesByReceipt, toRemove, _ -> true);
    }

    private void pruneWatchesToLimit(int limit) {
        if (watchesById.size() <= limit) {
            return;
        }
        int toRemove = watchesById.size() - limit;
        toRemove = removeMatchingEntries(watchesById, toRemove, w -> !isActiveWatch(w));
        removeMatchingEntries(watchesById, toRemove, _ -> true);
    }

    private static <K, V> int removeMatchingEntries(Map<K, V> map, int remaining, java.util.function.Predicate<V> predicate) {
        if (remaining <= 0) {
            return 0;
        }
        int left = remaining;
        java.util.Iterator<Map.Entry<K, V>> it = map.entrySet().iterator();
        while (left > 0 && it.hasNext()) {
            if (predicate.test(it.next().getValue())) {
                it.remove();
                left--;
            }
        }
        return left;
    }

    private String buildBoundedSnapshotJson(long nextGen) {
        String snapJson = serializeSnapshot(nextGen);
        while (snapJson.getBytes(StandardCharsets.UTF_8).length > maxSnapshotBytes
            && (noticesByReceipt.size() + watchesById.size() > 1)) {
            int total = noticesByReceipt.size() + watchesById.size();
            int dropBudget = Math.clamp(total / 4, 1, total - 1);
            dropBudget = removeMatchingEntries(noticesByReceipt, dropBudget, n -> n.ackedAt() != null);
            dropBudget = removeMatchingEntries(watchesById, dropBudget, w -> !isActiveWatch(w));
            dropBudget = removeMatchingEntries(noticesByReceipt, dropBudget, _ -> true);
            removeMatchingEntries(watchesById, dropBudget, _ -> true);
            snapJson = serializeSnapshot(nextGen);
        }
        rebuildNaturalNoticeIndex();
        return snapJson;
    }

    private String serializeSnapshot(long nextGen) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("schemaVersion", 1);
        snap.put("generation", nextGen);
        snap.put("nextSeq", nextSeq);
        snap.put("watches", new ArrayList<>(watchesById.values()));
        snap.put("notices", new ArrayList<>(noticesByReceipt.values()));
        return jsonMapper.writeValueAsString(snap) + "\n";
    }

    private void rebuildNaturalNoticeIndex() {
        naturalNoticeKeyToReceipt.clear();
        for (NoticeEntry n : noticesByReceipt.values()) {
            naturalNoticeKeyToReceipt.put(
                naturalNoticeKey(n.host(), n.sessionId(), n.routeName(), n.requestId(), n.outcome()),
                n.receipt()
            );
        }
    }

    private WatchEntry findMatchingWatchLocked(String routeName, String host, String sessionId, String requestId, String operationKey) {
        for (WatchEntry w : watchesById.values()) {
            if (!isActiveWatch(w)) {
                continue;
            }
            if (!w.routeName().equals(routeName) || !w.host().equals(host) || !w.sessionId().equals(sessionId)) {
                continue;
            }
            if (requestId != null && requestId.equals(w.requestId())) {
                return w;
            }
            if (operationKey != null && operationKey.equals(w.operationKey())) {
                return w;
            }
        }
        return null;
    }

    private void indexNotice(NoticeEntry entry) {
        noticesByReceipt.put(entry.receipt(), entry);
        naturalNoticeKeyToReceipt.put(
            naturalNoticeKey(entry.host(), entry.sessionId(), entry.routeName(), entry.requestId(), entry.outcome()),
            entry.receipt()
        );
        if (entry.seq() > nextSeq) {
            nextSeq = entry.seq();
        }
    }

    private static int readFully(FileChannel channel, ByteBuffer buf, long pos) throws IOException {
        int total = 0;
        long cursor = pos;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, cursor);
            if (n < 0) {
                break;
            }
            total += n;
            cursor += n;
        }
        return total;
    }

    private static int crc32c(byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    private static Instant parseInstantOrNull(String raw, Instant fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ex) {
            LOG.warn("Falling back on unparseable timestamp '{}'", sanitizeForLog(raw), ex);
            return fallback;
        }
    }

    private static String sanitizeForLog(String value) {
        StringBuilder out = new StringBuilder(Math.min(value.length(), 128));
        for (int i = 0; i < value.length() && out.length() < 128; ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                out.append('?');
            } else {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    private static String naturalNoticeKey(String host, String sessionId, String routeName, String requestId, String outcome) {
        return host + "|" + sessionId + "|" + routeName + "|" + requestId + "|" + outcome;
    }

    private static boolean isActiveWatch(WatchEntry watch) {
        return WatchState.fromWireValue(watch.status()).orElse(null) == WatchState.ACTIVE;
    }

    private static HostKind validateHost(String host) {
        return HostKind.requireWireValue(host, "Unsupported host");
    }

    private static void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_PATTERN.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid sessionId");
        }
    }

    private static void validateDeserializedWatchEntry(WatchEntry entry, boolean snapshot) {
        if (entry == null
            || isBlankStr(entry.watchId())
            || isBlankStr(entry.routeName())
            || isBlankStr(entry.host())
            || isBlankStr(entry.sessionId())
            || isBlankStr(entry.status())) {
            String msg = (snapshot ? "Daemon snapshot" : "WAL") + " watch entry is missing required fields";
            if (snapshot) {
                throw new IllegalStateException(msg);
            }
            throw new IllegalArgumentException(msg);
        }
    }

    private static void validateDeserializedNoticeEntry(NoticeEntry entry, boolean snapshot) {
        if (entry == null
            || isBlankStr(entry.receipt())
            || isBlankStr(entry.claim())
            || isBlankStr(entry.routeName())
            || isBlankStr(entry.host())
            || isBlankStr(entry.sessionId())
            || isBlankStr(entry.requestId())
            || isBlankStr(entry.outcome())
            || isBlankStr(entry.createdAt())) {
            String msg = (snapshot ? "Daemon snapshot" : "WAL") + " notice entry is missing required fields";
            if (snapshot) {
                throw new IllegalStateException(msg);
            }
            throw new IllegalArgumentException(msg);
        }
    }

    private static boolean isBlankStr(String value) {
        return value == null || value.isBlank();
    }

    private static String normalizeRouteName(String routeName) {
        if (routeName == null || routeName.isEmpty()) {
            return "default";
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(routeName, "routeName");
        if (!ROUTE_PATTERN.matcher(routeName).matches()) {
            throw new IllegalArgumentException("Invalid routeName: " + routeName);
        }
        return routeName;
    }

    private static String requireHex48(String id) {
        if (id == null || !HEX48.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid 48-hex requestId: " + id);
        }
        return id;
    }

    private static String normalizeOptionalHex48(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(id, "requestId");
        return requireHex48(id);
    }

    private static String normalizeOptionalOperationKey(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(key, "operationKey");
        if (!OP_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid operationKey: " + key);
        }
        return key;
    }

    private static String normalizeOptionalTarget(String target) {
        if (target == null || target.isEmpty()) {
            return null;
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(target, "target");
        if (!TARGET_PATTERN.matcher(target).matches()) {
            throw new IllegalArgumentException("Invalid target: " + target);
        }
        return target;
    }

    private static String requireTerminalOutcome(String outcome) {
        return TerminalOperationStates.requireTerminalState(outcome).name();
    }

    public record WatchEntry(
        String watchId,
        String routeName,
        String host,
        String sessionId,
        String requestId,
        String operationKey,
        String target,
        long lastSeenVersion,
        String status,
        String createdAt,
        String updatedAt,
        String expiresAt
    ) {
    }

    public record NoticeEntry(
        long seq,
        String receipt,
        String claim,
        String routeName,
        String host,
        String sessionId,
        String requestId,
        String operationKey,
        String target,
        String outcome,
        int exitCode,
        boolean terminal,
        String createdAt,
        String wakeState,
        String wakeLeaseUntil,
        int wakeAttempts,
        String wakeReason,
        String ackedAt
    ) {
    }

    public record RecordOutcome(boolean inserted, NoticeEntry notice) {
    }
}
