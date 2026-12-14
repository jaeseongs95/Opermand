package io.github.jaeseongs95.opermand.client.inbox;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Durable metadata-only local completion inbox for hook delivery and explicit ACK handling.
 */
public final class CompletionInbox {

    private static final SafeFilesystem SHARED_FS = new SafeFilesystem();

    private final Path inboxFile;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final SafeFilesystem fs;
    private final LongSupplier nanoClock;

    public CompletionInbox(Path inboxFile, JsonMapper jsonMapper, Clock clock) {
        this(inboxFile, jsonMapper, clock, new SafeFilesystem(), System::nanoTime);
    }

    CompletionInbox(Path inboxFile, JsonMapper jsonMapper, Clock clock, SafeFilesystem fs, LongSupplier nanoClock) {
        this.fs = Objects.requireNonNull(fs, "fs");
        this.inboxFile = this.fs.validateSafePath(Objects.requireNonNull(inboxFile, "inboxFile"));
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public Path inboxFile() {
        return inboxFile;
    }

    public void record(CompletionNotice notice) {
        Objects.requireNonNull(notice, "notice");
        ensureParentDirectory();
        withInboxLock(() -> {
            List<CompletionNotice> entries = new ArrayList<>(readAll());
            boolean updated = false;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).receipt().equals(notice.receipt())) {
                    entries.set(i, notice);
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                entries.add(notice);
            }
            writeAll(entries);
            return null;
        });
    }

    public List<CompletionNotice> listPending(String host, String sessionId) {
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
                writeAll(entries);
                return acknowledged;
            }
            throw new IllegalArgumentException("Receipt not found in inbox: " + receipt);
        });
    }

    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> JVM_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

    private <T> T withInboxLock(java.util.function.Supplier<T> action) {
        Path lockFile = validateSafePath(inboxFile.resolveSibling(inboxFile.getFileName().toString() + ".lock"));
        Object jvmLock = JVM_LOCKS.computeIfAbsent(lockFile, ignored -> new Object());
        synchronized (jvmLock) {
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
        }
    }

    public List<CompletionNotice> waitForPending(String host, String sessionId, long timeoutMs) {
        long clampedTimeoutMs = Math.max(0L, timeoutMs);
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
                key.reset();
                List<CompletionNotice> pending = listPending(host, sessionId);
                if (!pending.isEmpty()) {
                    return pending;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return listPending(host, sessionId);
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
        try (InputStream in = Files.newInputStream(inboxFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             BufferedReader reader = new BufferedReader(
                 new InputStreamReader(
                     in,
                     StandardCharsets.UTF_8.newDecoder()
                         .onMalformedInput(CodingErrorAction.REPORT)
                         .onUnmappableCharacter(CodingErrorAction.REPORT)
                 )
             )) {
            List<CompletionNotice> notices = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                notices.add(jsonMapper.readValue(line, CompletionNotice.class));
            }
            return notices;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Corrupted completion inbox JSON in " + inboxFile, ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading completion inbox: " + inboxFile, ex);
        }
    }

    private void writeAll(List<CompletionNotice> notices) {
        ensureParentDirectory();
        StringBuilder sb = new StringBuilder();
        try {
            for (CompletionNotice notice : notices) {
                sb.append(jsonMapper.writeValueAsString(toSafeMap(notice))).append('\n');
            }
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed serializing completion inbox", ex);
        }
        fs.writeAtomicFsync(inboxFile, sb.toString());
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
}
