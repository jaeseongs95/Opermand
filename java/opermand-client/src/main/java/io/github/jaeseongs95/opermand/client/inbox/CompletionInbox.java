package io.github.jaeseongs95.opermand.client.inbox;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import org.jspecify.annotations.NonNull;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.fs.PathLockTable;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Durable metadata-only local completion inbox for hook delivery and explicit ACK handling.
 *
 * <p>Uses append-only NDJSON writes with periodic atomic compaction and deterministic retention
 * pruning so long-running daemons stay bounded in disk size, entry count, and memory usage
 * without incurring {@code O(N^2)} full-file rewrites on every notice.
 */
public final class CompletionInbox {

    public static final int MAX_ENTRIES = 512;
    public static final int MAX_INBOX_BYTES = 512 * 1024;
    static final int COMPACT_RETAIN_ENTRIES = 448;
    static final int COMPACT_AFTER_APPENDS = 64;
    static final int COMPACT_RETAIN_BYTES = 384 * 1024;
    static final int COMPACT_TRIGGER_BYTES = 512 * 1024;
    static final int MAX_READ_BYTES = 1_048_576;
    static final int MAX_READ_LINES = 4_096;
    static final Duration ACKED_RETENTION = Duration.ofDays(7);

    private static final SafeFilesystem SHARED_FS = SafeFilesystem.INSTANCE;
    private static final PathLockTable JVM_LOCKS = new PathLockTable();

    private final Path inboxFile;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final SafeFilesystem fs;
    private final LongSupplier nanoClock;
    private final int maxEntries;
    private final int compactRetainEntries;
    private final int compactAfterAppends;
    private final int compactRetainBytes;
    private final int compactTriggerBytes;
    private final boolean fsyncOnAppend;
    private final AtomicInteger appendsSinceCompact = new AtomicInteger(0);
    private final AtomicInteger compactionCount = new AtomicInteger(0);

    public CompletionInbox(Path inboxFile, JsonMapper jsonMapper, Clock clock) {
        this(inboxFile, jsonMapper, clock, SHARED_FS, System::nanoTime,
            MAX_ENTRIES, COMPACT_RETAIN_ENTRIES, COMPACT_AFTER_APPENDS, COMPACT_RETAIN_BYTES, COMPACT_TRIGGER_BYTES, true);
    }

    CompletionInbox(Path inboxFile, JsonMapper jsonMapper, Clock clock, SafeFilesystem fs, LongSupplier nanoClock) {
        this(inboxFile, jsonMapper, clock, fs, nanoClock,
            MAX_ENTRIES, COMPACT_RETAIN_ENTRIES, COMPACT_AFTER_APPENDS, COMPACT_RETAIN_BYTES, COMPACT_TRIGGER_BYTES, true);
    }

    CompletionInbox(
        Path inboxFile,
        JsonMapper jsonMapper,
        Clock clock,
        SafeFilesystem fs,
        LongSupplier nanoClock,
        int maxEntries,
        int compactRetainEntries,
        int compactAfterAppends,
        int compactRetainBytes,
        int compactTriggerBytes,
        boolean fsyncOnAppend
    ) {
        this.fs = Objects.requireNonNull(fs, "fs");
        this.inboxFile = this.fs.validateSafePath(Objects.requireNonNull(inboxFile, "inboxFile"));
        this.jsonMapper = io.github.jaeseongs95.opermand.client.ClientHttpSupport.strictJsonMapper(
            Objects.requireNonNull(jsonMapper, "jsonMapper")
        );
        this.clock = Objects.requireNonNull(clock, "clock");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.maxEntries = maxEntries;
        this.compactRetainEntries = compactRetainEntries;
        this.compactAfterAppends = compactAfterAppends;
        this.compactRetainBytes = compactRetainBytes;
        this.compactTriggerBytes = compactTriggerBytes;
        this.fsyncOnAppend = fsyncOnAppend;
    }

    public Path inboxFile() {
        return inboxFile;
    }

    int compactionCount() {
        return compactionCount.get();
    }

    public void record(CompletionNotice notice) {
        Objects.requireNonNull(notice, "notice");
        ensureParentDirectory();
        withInboxLock(() -> {
            String serializedLine = serializeNoticeLine(notice);
            byte[] lineBytes = serializedLine.getBytes(StandardCharsets.UTF_8);
            if (!Files.exists(inboxFile, LinkOption.NOFOLLOW_LINKS)) {
                fs.writeAtomicFsync(inboxFile, serializedLine);
                appendsSinceCompact.set(0);
                return null;
            }
            fs.rejectReparsePoint(inboxFile, false);
            long currentSize = currentFileSize();
            int pendingAppends = appendsSinceCompact.incrementAndGet();
            if (currentSize + lineBytes.length > compactTriggerBytes || pendingAppends >= compactAfterAppends) {
                List<CompletionNotice> entries = new ArrayList<>(readAll());
                upsertEntry(entries, notice);
                compactAndWrite(entries);
                appendsSinceCompact.set(0);
                compactionCount.incrementAndGet();
            } else {
                appendLine(lineBytes);
            }
            return null;
        });
    }

    public List<CompletionNotice> listPending(String host, String sessionId) {
        if (!Files.exists(inboxFile, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        return withInboxLock(() -> {
            List<CompletionNotice> result = new ArrayList<>();
            for (CompletionNotice entry : readAll()) {
                if (!entry.isPending()) {
                    continue;
                }
                if (host != null && !host.isBlank() && !entry.host().equals(host)) {
                    continue;
                }
                if (sessionId != null && !sessionId.isBlank() && !entry.sessionId().equals(sessionId)) {
                    continue;
                }
                result.add(entry);
            }
            return List.copyOf(result);
        });
    }

    public CompletionNotice ack(String host, String sessionId, String receipt, String claim) {
        if (host == null || host.isBlank() || sessionId == null || sessionId.isBlank()
            || receipt == null || receipt.isBlank() || claim == null || claim.isBlank()) {
            throw new IllegalArgumentException("host, sessionId, receipt, and claim are required for ack");
        }
        ensureParentDirectory();
        return withInboxLock(() -> {
            List<CompletionNotice> entries = new ArrayList<>(readAll());
            String now = Instant.now(clock).toString();
            for (int i = 0; i < entries.size(); i++) {
                CompletionNotice current = entries.get(i);
                if (!current.receipt().equals(receipt)) {
                    continue;
                }
                if (!current.host().equals(host) || !current.sessionId().equals(sessionId)) {
                    throw new IllegalArgumentException("ACK rejected: host or session does not match receipt " + receipt);
                }
                if (!current.claim().equals(claim)) {
                    throw new IllegalArgumentException("ACK rejected: stale or mismatched claim for receipt " + receipt);
                }
                if (!current.isPending()) {
                    return current;
                }
                CompletionNotice acknowledged = current.acknowledge(now);
                entries.set(i, acknowledged);
                byte[] lineBytes = serializeNoticeLine(acknowledged).getBytes(StandardCharsets.UTF_8);
                long currentSize = currentFileSize();
                int pendingAppends = appendsSinceCompact.incrementAndGet();
                if (entries.size() > maxEntries
                    || currentSize + lineBytes.length > compactTriggerBytes
                    || pendingAppends >= compactAfterAppends) {
                    compactAndWrite(entries);
                    appendsSinceCompact.set(0);
                    compactionCount.incrementAndGet();
                } else {
                    appendLine(lineBytes);
                }
                return acknowledged;
            }
            throw new IllegalArgumentException("Receipt not found in inbox: " + receipt);
        });
    }

    private <T> T withInboxLock(java.util.function.Supplier<T> action) {
        Path lockFile = validateSafePath(inboxFile.resolveSibling(inboxFile.getFileName().toString() + ".lock"));
        ReentrantLock jvmLock = JVM_LOCKS.get(lockFile);
        jvmLock.lock();
        try {
            fs.rejectSymlinkChain(lockFile);
            fs.rejectReparsePoint(lockFile, false);
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.lock()) {
                if (!lock.isValid()) {
                    throw new IOException("Acquired invalid file lock for " + lockFile);
                }
                fs.applyOwnerFilePermissions(lockFile);
                return action.get();
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed locking completion inbox: " + lockFile, ex);
            }
        } finally {
            jvmLock.unlock();
        }
    }

    public List<CompletionNotice> waitForPending(String host, String sessionId, long timeoutMs) {
        long clampedTimeoutMs = Math.max(0L, timeoutMs);
        if (Thread.currentThread().isInterrupted()) {
            return List.of();
        }
        List<CompletionNotice> immediate = listPending(host, sessionId);
        if (!immediate.isEmpty() || clampedTimeoutMs == 0L) {
            return immediate;
        }
        ensureParentDirectory();
        Path dir = inboxFile.getParent();
        if (dir == null) {
            return listPending(host, sessionId);
        }
        long deadlineNanos = nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(clampedTimeoutMs);
        try (WatchService watchService = dir.getFileSystem().newWatchService()) {
            dir.register(
                watchService,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY
            );
            // Re-check after register to avoid missing writes between initial read and watch registration.
            List<CompletionNotice> afterRegister = listPending(host, sessionId);
            if (!afterRegister.isEmpty()) {
                return afterRegister;
            }
            while (true) {
                long remainingNanos = deadlineNanos - nanoClock.getAsLong();
                if (remainingNanos <= 0L) {
                    return listPending(host, sessionId);
                }
                WatchKey key = watchService.poll(remainingNanos, TimeUnit.NANOSECONDS);
                if (key == null) {
                    return listPending(host, sessionId);
                }
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW || inboxFile.getFileName().equals(event.context())) {
                        break;
                    }
                }
                if (!key.reset()) {
                    return listPending(host, sessionId);
                }
                List<CompletionNotice> pending = listPending(host, sessionId);
                if (!pending.isEmpty()) {
                    return pending;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed watching completion inbox: " + inboxFile, ex);
        }
    }

    private List<CompletionNotice> readAll() {
        fs.rejectSymlinkChain(inboxFile);
        if (!Files.exists(inboxFile, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        if (!Files.isRegularFile(inboxFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Inbox path is not a regular file: " + inboxFile);
        }
        try {
            long size = Files.size(inboxFile);
            if (size > MAX_READ_BYTES) {
                throw new IllegalStateException(
                    "Completion inbox exceeds maximum allowed size of " + MAX_READ_BYTES + " bytes: " + inboxFile
                );
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed inspecting completion inbox size: " + inboxFile, ex);
        }
        try (InputStream rawIn = Files.newInputStream(inboxFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             InputStream boundedIn = new BoundedInputStream(rawIn, inboxFile);
             BufferedReader reader = new BufferedReader(
                 new InputStreamReader(
                     boundedIn,
                     StandardCharsets.UTF_8.newDecoder()
                         .onMalformedInput(CodingErrorAction.REPORT)
                         .onUnmappableCharacter(CodingErrorAction.REPORT)
                 )
             )) {
            Map<String, CompletionNotice> byReceipt = new LinkedHashMap<>();
            int linesRead = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                linesRead++;
                if (linesRead > MAX_READ_LINES) {
                    throw new IllegalStateException(
                        "Completion inbox exceeds maximum allowed line count of " + MAX_READ_LINES + ": " + inboxFile
                    );
                }
                CompletionNotice parsed = jsonMapper.readValue(line, CompletionNotice.class);
                if (parsed == null || parsed.receipt() == null || parsed.receipt().isBlank()) {
                    throw new IllegalStateException("Corrupted completion inbox JSON entry in " + inboxFile);
                }
                byReceipt.put(parsed.receipt(), parsed);
            }
            return List.copyOf(byReceipt.values());
        } catch (JacksonException ex) {
            throw new IllegalStateException("Corrupted completion inbox JSON in " + inboxFile, ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading completion inbox: " + inboxFile, ex);
        }
    }

    private void appendLine(byte[] lineBytes) {
        try (FileChannel ch = FileChannel.open(
            inboxFile,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
            LinkOption.NOFOLLOW_LINKS
        )) {
            ByteBuffer buf = ByteBuffer.wrap(lineBytes);
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new IOException("Completion inbox file channel write made no progress");
                }
            }
            if (fsyncOnAppend) {
                ch.force(true);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed appending to completion inbox: " + inboxFile, ex);
        }
    }

    private long currentFileSize() {
        try {
            return Files.size(inboxFile);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading completion inbox size: " + inboxFile, ex);
        }
    }

    private static void upsertEntry(List<CompletionNotice> entries, CompletionNotice notice) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).receipt().equals(notice.receipt())) {
                entries.set(i, notice);
                return;
            }
        }
        entries.add(notice);
    }

    private void compactAndWrite(List<CompletionNotice> entries) {
        Instant cutoff = Instant.now(clock).minus(ACKED_RETENTION);
        List<SerializedNotice> items = new ArrayList<>(entries.size());
        java.util.ArrayDeque<Integer> ackedIndices = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<Integer> pendingIndices = new java.util.ArrayDeque<>();
        int totalBytes = 0;
        for (CompletionNotice entry : entries) {
            if (!entry.isPending() && isOlderThan(entry, cutoff)) {
                continue;
            }
            String line = serializeNoticeLine(entry);
            int byteLen = line.getBytes(StandardCharsets.UTF_8).length;
            int idx = items.size();
            items.add(new SerializedNotice(line, byteLen));
            totalBytes += byteLen;
            if (entry.isPending()) {
                pendingIndices.addLast(idx);
            } else {
                ackedIndices.addLast(idx);
            }
        }
        boolean[] dropped = new boolean[items.size()];
        int kept = items.size();
        while (kept > compactRetainEntries || (totalBytes > compactRetainBytes && kept > 1)) {
            int dropIdx = !ackedIndices.isEmpty() ? ackedIndices.removeFirst() : pendingIndices.removeFirst();
            dropped[dropIdx] = true;
            totalBytes -= items.get(dropIdx).byteLength();
            kept--;
        }
        StringBuilder sb = new StringBuilder(Math.max(0, totalBytes));
        for (int i = 0; i < items.size(); i++) {
            if (!dropped[i]) {
                sb.append(items.get(i).line());
            }
        }
        ensureParentDirectory();
        fs.writeAtomicFsync(inboxFile, sb.toString());
    }

    private record SerializedNotice(String line, int byteLength) {
    }

    private static boolean isOlderThan(CompletionNotice notice, Instant cutoff) {
        String timestamp = notice.ackedAt() != null && !notice.ackedAt().isBlank()
            ? notice.ackedAt()
            : notice.createdAt();
        try {
            return Instant.parse(timestamp).isBefore(cutoff);
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    private String serializeNoticeLine(CompletionNotice notice) {
        try {
            return jsonMapper.writeValueAsString(toSafeMap(notice)) + '\n';
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed serializing completion inbox", ex);
        }
    }

    private static Map<String, Object> toSafeMap(CompletionNotice notice) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("receipt", notice.receipt());
        map.put("claim", notice.claim());
        map.put("host", notice.host());
        map.put("sessionId", notice.sessionId());
        map.put("requestId", notice.requestId());
        map.put("operationKey", notice.operationKey());
        map.put("target", notice.target());
        map.put("outcome", notice.outcome());
        map.put("exitCode", notice.exitCode());
        map.put("terminal", notice.terminal());
        map.put("createdAt", notice.createdAt());
        if (notice.ackedAt() != null) {
            map.put("ackedAt", notice.ackedAt());
        }
        return map;
    }

    private void ensureParentDirectory() {
        fs.rejectSymlinkChain(inboxFile);
        Path parent = inboxFile.getParent();
        if (parent == null) {
            return;
        }
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Inbox parent path is not a directory: " + parent);
        }
        fs.ensureOwnerDirectory(parent);
    }

    public static Path validateSafePath(String rawPath) {
        return SHARED_FS.validateSafePath(rawPath);
    }

    public static Path validateSafePath(Path path) {
        return SHARED_FS.validateSafePath(path);
    }

    public static boolean isUnsafeUncOrDriveRelative(String raw) {
        return SHARED_FS.isUnsafeUncOrDriveRelative(raw);
    }

    private static final class BoundedInputStream extends FilterInputStream {

        private final Path file;
        private int totalRead;

        private BoundedInputStream(InputStream in, Path file) {
            super(in);
            this.file = file;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte @NonNull [] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                totalRead += n;
                if (totalRead > MAX_READ_BYTES) {
                    throw new IllegalStateException(
                        "Completion inbox exceeds maximum allowed size of " + MAX_READ_BYTES + " bytes: " + file
                    );
                }
            }
            return n;
        }
    }
}
