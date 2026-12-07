package io.github.jaeseongs95.opermand.client.inbox;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Durable metadata-only local completion inbox for hook delivery and explicit ACK handling.
 */
public final class CompletionInbox {

    private static final Pattern RESERVED_WINDOWS_NAME = Pattern.compile("^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$");
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    );

    private final Path inboxFile;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public CompletionInbox(Path inboxFile, JsonMapper jsonMapper, Clock clock) {
        this.inboxFile = validateSafePath(Objects.requireNonNull(inboxFile, "inboxFile"));
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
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
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock lock = channel.lock()) {
                if (!lock.isValid()) {
                    throw new IOException("Acquired invalid file lock for " + lockFile);
                }
                applyOwnerFilePermissions(lockFile);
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
        Instant deadline = Instant.now(clock).plusMillis(clampedTimeoutMs);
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
                long remainingMs = deadline.toEpochMilli() - Instant.now(clock).toEpochMilli();
                if (remainingMs <= 0L) {
                    return listPending(host, sessionId);
                }
                WatchKey key = watchService.poll(remainingMs, TimeUnit.MILLISECONDS);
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
        validateNoSymlinkChain(inboxFile);
        if (!Files.exists(inboxFile)) {
            return List.of();
        }
        if (!Files.isRegularFile(inboxFile)) {
            throw new IllegalStateException("Inbox path is not a regular file: " + inboxFile);
        }
        try {
            List<String> lines = Files.readAllLines(inboxFile, StandardCharsets.UTF_8);
            List<CompletionNotice> notices = new ArrayList<>();
            for (String line : lines) {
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
        Path parent = inboxFile.getParent();
        StringBuilder sb = new StringBuilder();
        try {
            for (CompletionNotice notice : notices) {
                sb.append(jsonMapper.writeValueAsString(toSafeMap(notice))).append('\n');
            }
            Path tempFile = Files.createTempFile(parent, "inbox-", ".tmp");
            try {
                applyOwnerFilePermissions(tempFile);
                Files.writeString(tempFile, sb.toString(), StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
                applyOwnerFilePermissions(tempFile);
                try {
                    Files.move(tempFile, inboxFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tempFile, inboxFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tempFile);
            }
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed serializing completion inbox", ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing completion inbox: " + inboxFile, ex);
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
        validateNoSymlinkChain(inboxFile);
        Path parent = inboxFile.getParent();
        if (parent == null) {
            return;
        }
        try {
            if (!Files.exists(parent)) {
                if (supportsPosix()) {
                    Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS));
                } else {
                    Files.createDirectories(parent);
                }
            } else if (!Files.isDirectory(parent)) {
                throw new IllegalStateException("Inbox parent path is not a directory: " + parent);
            }
            applyOwnerPermissions(parent, true);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed creating inbox directory: " + parent, ex);
        }
    }

    private static void applyOwnerFilePermissions(Path file) throws IOException {
        applyOwnerPermissions(file, false);
    }

    private static void applyOwnerPermissions(Path path, boolean directory) throws IOException {
        if (supportsPosix()) {
            Files.setPosixFilePermissions(path, directory ? OWNER_DIR_PERMS : OWNER_FILE_PERMS);
            return;
        }
        AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (aclView != null) {
            UserPrincipal owner = aclView.getOwner();
            AclEntry ownerFullControl = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
            aclView.setAcl(List.of(ownerFullControl));
        }
    }

    private static boolean supportsPosix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    public static Path validateSafePath(String rawPath) {
        Objects.requireNonNull(rawPath, "rawPath");
        rejectUncOrMixedPrefix(rawPath);
        return validateSafePath(Path.of(rawPath));
    }

    public static Path validateSafePath(Path path) {
        String raw = path.toString();
        rejectUncOrMixedPrefix(raw);
        for (int i = 0; i < path.getNameCount(); i++) {
            String segment = path.getName(i).toString();
            if ("..".equals(segment) || ".".equals(segment) && raw.contains("..")) {
                throw new IllegalArgumentException("Relative parent traversal is forbidden in inbox path: " + raw);
            }
            if (RESERVED_WINDOWS_NAME.matcher(segment).matches()) {
                throw new IllegalArgumentException("Reserved Windows device name is forbidden in inbox path: " + segment);
            }
        }
        Path normalized = path.toAbsolutePath().normalize();
        Path root = normalized.getRoot();
        if (root != null) {
            String rootText = root.toString();
            if (rootText.startsWith("\\\\") || rootText.startsWith("//")) {
                throw new IllegalArgumentException("UNC root is forbidden in inbox path: " + raw);
            }
        }
        validateNoSymlinkChain(normalized);
        return normalized;
    }

    private static void rejectUncOrMixedPrefix(String raw) {
        if (raw.startsWith("\\\\") || raw.startsWith("//") || raw.startsWith("\\/") || raw.startsWith("/\\")) {
            throw new IllegalArgumentException("UNC or device inbox paths are forbidden: " + raw);
        }
        if (isWindowsDriveRelative(raw)) {
            throw new IllegalArgumentException("Windows drive-relative inbox paths are forbidden: " + raw);
        }
    }

    private static boolean isWindowsDriveRelative(String raw) {
        if (raw.length() < 2 || raw.charAt(1) != ':') {
            return false;
        }
        char drive = raw.charAt(0);
        boolean asciiLetter = (drive >= 'A' && drive <= 'Z') || (drive >= 'a' && drive <= 'z');
        if (!asciiLetter) {
            return false;
        }
        return raw.length() == 2 || (raw.charAt(2) != '\\' && raw.charAt(2) != '/');
    }

    private static void validateNoSymlinkChain(Path target) {
        Path cursor = target;
        while (cursor != null) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symbolic link or reparse point is forbidden in inbox path: " + cursor);
                }
            } catch (java.nio.file.NoSuchFileException missing) {
                // Missing ancestor/leaf is safe; dangling symlinks are caught above before reaching here.
                cursor = cursor.getParent();
                continue;
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed inspecting inbox path attributes: " + cursor, ex);
            }
            cursor = cursor.getParent();
        }
    }
}
