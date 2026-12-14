package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.LongUnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Ensures a background fallback watcher process is running without duplicating live instances
 * and without suffering OS PID-reuse lockouts or concurrent check-spawn-write TOCTOU races.
 *
 * <p>Uses two complementary kernel-backed safeguards:
 * <ol>
 *   <li>An exclusive launch-serialization lock ({@code <pidFile>.spawn.lock}) paired with an in-JVM
 *       per-path {@link ReentrantLock} to eliminate concurrent check-spawn-write races.</li>
 *   <li>An OS kernel {@link FileLock} held for the watcher process lifetime on
 *       {@link #aliveLockPath(Path)} ({@code <pidFile>.alive}), backed by structured process-identity
 *       verification ({@code pid|startEpochMillis|executableName}) during the brief startup window.</li>
 * </ol>
 */
public final class HookLauncher {

    private static final Logger LOG = LoggerFactory.getLogger(HookLauncher.class);
    private static final SafeFilesystem SAFE_FS = new SafeFilesystem();
    private static final int MAX_PID_FILE_BYTES = 4_096;
    private static final ConcurrentHashMap<Path, ReentrantLock> IN_PROCESS_LOCKS = new ConcurrentHashMap<>();
    private static final int ATOMIC_MOVE_MAX_ATTEMPTS = 5;
    private static final long ATOMIC_MOVE_RETRY_BASE_MS = 25L;
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    );

    @FunctionalInterface
    interface MoveOperation {
        void move(Path source, Path target, boolean atomic) throws IOException;
    }

    private final CommandRunner runner;
    private final BiPredicate<ResidentRecord, AutostartConfig> residentAliveCheck;
    private final LongUnaryOperator startTimeResolver;

    /** Held kernel lock handle released without checked exceptions when a watcher exits. */
    @FunctionalInterface
    public interface WatcherLock extends AutoCloseable {
        @Override
        void close();
    }

    public HookLauncher(CommandRunner runner) {
        this(runner, HookLauncher::isVerifiedProcessAlive, HookLauncher::resolveStartEpochMillis);
    }

    HookLauncher(
        CommandRunner runner,
        BiPredicate<ResidentRecord, AutostartConfig> residentAliveCheck,
        LongUnaryOperator startTimeResolver
    ) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.residentAliveCheck = Objects.requireNonNull(residentAliveCheck, "residentAliveCheck");
        this.startTimeResolver = Objects.requireNonNull(startTimeResolver, "startTimeResolver");
    }

    /** Returns the sibling kernel alive-lock file path associated with {@code pidFile}. */
    public static Path aliveLockPath(Path pidFile) {
        Path normalized = Objects.requireNonNull(pidFile, "pidFile").toAbsolutePath().normalize();
        Path parent = Objects.requireNonNull(normalized.getParent(), "PID file parent");
        return parent.resolve(normalized.getFileName().toString() + ".alive");
    }

    private static Path spawnLockPath(Path pidFile) {
        Path parent = Objects.requireNonNull(pidFile.getParent(), "PID file parent");
        return parent.resolve(pidFile.getFileName().toString() + ".spawn.lock");
    }

    /**
     * Acquires a non-blocking OS kernel {@link FileLock} on {@code aliveLockFile} to prove liveness
     * of a fallback watcher process without relying on reusable OS PIDs. Returns {@link Optional#empty()}
     * when another live watcher already holds the lock.
     */
    public static Optional<WatcherLock> tryAcquireWatcherAliveLock(Path aliveLockFile) {
        Path normalized = Objects.requireNonNull(aliveLockFile, "aliveLockFile").toAbsolutePath().normalize();
        Path parent = Objects.requireNonNull(normalized.getParent(), "aliveLockFile parent");
        FileChannel channel = null;
        FileLock lock = null;
        try {
            rejectSymlinkChain(normalized);
            Files.createDirectories(parent);
            applyOwnerPermissions(parent, true);
            rejectLinkOrDirectory(normalized);
            channel = FileChannel.open(normalized, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            applyOwnerPermissions(normalized, false);
            lock = channel.tryLock();
            if (lock == null) {
                closeLockQuietly(null, channel);
                return Optional.empty();
            }
            FileChannel heldChannel = channel;
            FileLock heldLock = lock;
            return Optional.of(() -> closeLockQuietly(heldLock, heldChannel));
        } catch (OverlappingFileLockException busy) {
            closeLockQuietly(lock, channel);
            return Optional.empty();
        } catch (IOException ex) {
            closeLockQuietly(lock, channel);
            throw new UncheckedIOException("Failed acquiring watcher alive lock: " + normalized, ex);
        }
    }

    /**
     * Checks whether a verified live watcher already exists for {@code pidFile}; if not, atomically
     * launches {@code config} detached via {@link CommandRunner}, records its process identity, and
     * returns a launched status.
     */
    public LaunchOutcome ensureResident(AutostartConfig config, Path pidFile) {
        return ensureResident(config, pidFile, Set.of());
    }

    public LaunchOutcome ensureResident(AutostartConfig config, Path pidFile, Set<String> preserveEnvKeys) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(pidFile, "pidFile");
        Objects.requireNonNull(preserveEnvKeys, "preserveEnvKeys");
        Path safePidFile = pidFile.toAbsolutePath().normalize();
        Path safeWorkDir = config.workingDirectory().toAbsolutePath().normalize();
        Path aliveLock = aliveLockPath(safePidFile);
        Path spawnLock = spawnLockPath(safePidFile);
        Path parent = Objects.requireNonNull(safePidFile.getParent(), "PID file parent");

        if (Files.isDirectory(safePidFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UncheckedIOException(
                "Failed writing resident PID file: " + safePidFile,
                new IOException("PID path is a directory: " + safePidFile)
            );
        }

        ReentrantLock inProcessLock = IN_PROCESS_LOCKS.computeIfAbsent(spawnLock, ignored -> new ReentrantLock());
        inProcessLock.lock();
        try {
            rejectSymlinkChain(safePidFile);
            rejectSymlinkChain(safeWorkDir);
            Files.createDirectories(parent);
            applyOwnerPermissions(parent, true);
            rejectLinkOrDirectory(aliveLock);
            rejectLinkOrDirectory(spawnLock);
            try (FileChannel spawnChannel = FileChannel.open(spawnLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                FileLock spawnFileLock = spawnChannel.lock();
                try {
                    applyOwnerPermissions(spawnLock, false);
                    ResidentRecord existing = readResidentRecord(safePidFile);
                    if (isAliveLockHeld(aliveLock)) {
                        return new LaunchOutcome(false, existing != null ? existing.pid() : -1L);
                    }
                    if (existing != null && residentAliveCheck.test(existing, config)) {
                        return new LaunchOutcome(false, existing.pid());
                    }

                    List<String> command = new ArrayList<>();
                    command.add(config.executablePath().toString());
                    command.addAll(config.arguments());
                    try {
                        Files.createDirectories(safeWorkDir);
                    } catch (IOException ex) {
                        throw new UncheckedIOException("Failed creating resident working directory: " + safeWorkDir, ex);
                    }
                    long newPid = runner.spawnDetached(List.copyOf(command), safeWorkDir, preserveEnvKeys);
                    if (newPid <= 0) {
                        throw new IllegalStateException("spawnDetached returned invalid PID: " + newPid);
                    }
                    long startEpochMillis = startTimeResolver.applyAsLong(newPid);
                    String execName = executableFileName(config.executablePath());
                    writeRecordAtomically(safePidFile, new ResidentRecord(newPid, startEpochMillis, execName));
                    return new LaunchOutcome(true, newPid);
                } finally {
                    spawnFileLock.release();
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed coordinating resident launcher lock: " + safePidFile, ex);
        } finally {
            inProcessLock.unlock();
        }
    }

    private static boolean isAliveLockHeld(Path aliveLock) throws IOException {
        rejectLinkOrDirectory(aliveLock);
        if (Files.notExists(aliveLock, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (FileChannel ch = FileChannel.open(aliveLock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            FileLock probe = ch.tryLock();
            if (probe == null) {
                return true;
            }
            probe.release();
            return false;
        } catch (OverlappingFileLockException busy) {
            return true;
        }
    }

    private static void writeRecordAtomically(Path safePidFile, ResidentRecord record) throws IOException {
        Path parent = Objects.requireNonNull(safePidFile.getParent(), "PID file parent");
        rejectLinkOrDirectory(safePidFile);
        byte[] bytes = (record.serialize() + "\n").getBytes(StandardCharsets.UTF_8);
        Path temp = Files.createTempFile(parent, safePidFile.getFileName().toString() + ".", ".tmp");
        try {
            applyOwnerPermissions(temp, false);
            try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            applyOwnerPermissions(temp, false);
            moveAtomicallyWithRetry(temp, safePidFile, HookLauncher::performMove);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void performMove(Path source, Path target, boolean atomic) throws IOException {
        if (atomic) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void moveAtomicallyWithRetry(Path source, Path target, MoveOperation mover) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= ATOMIC_MOVE_MAX_ATTEMPTS; attempt++) {
            try {
                mover.move(source, target, true);
                return;
            } catch (AtomicMoveNotSupportedException unsupported) {
                mover.move(source, target, false);
                return;
            } catch (IOException ex) {
                lastError = ex;
                if (attempt == ATOMIC_MOVE_MAX_ATTEMPTS) {
                    break;
                }
                awaitMoveBackoff(attempt);
            }
        }
        throw lastError;
    }

    private static void awaitMoveBackoff(int attempt) throws IOException {
        try {
            new CountDownLatch(1).await(ATOMIC_MOVE_RETRY_BASE_MS * attempt, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while retrying atomic move", ie);
        }
    }

    private static void rejectLinkOrDirectory(Path path) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
                throw new IllegalArgumentException("Symlink, junction, or non-regular file rejected: " + path);
            }
        } catch (NoSuchFileException missing) {
            LOG.trace("Launcher state path does not yet exist: {}", path);
        }
    }

    private static void rejectSymlinkChain(Path path) throws IOException {
        Path cursor = path.getRoot();
        for (Path segment : path) {
            cursor = cursor == null ? segment : cursor.resolve(segment);
            try {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symlink or junction in path chain rejected: " + cursor);
                }
            } catch (NoSuchFileException missing) {
                break;
            }
        }
    }

    private static void applyOwnerPermissions(Path path, boolean directory) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(directory ? OWNER_DIR_PERMS : OWNER_FILE_PERMS);
            return;
        }
        applyAclOwnerPermissions(
            Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS),
            directory
        );
    }

    static void applyAclOwnerPermissions(AclFileAttributeView acl, boolean directory) throws IOException {
        if (acl == null) {
            return;
        }
        UserPrincipal owner = acl.getOwner();
        AclEntry.Builder builder = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) {
            builder.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        acl.setAcl(List.of(builder.build()));
    }

    private static ResidentRecord readResidentRecord(Path pidFile) {
        if (!Files.isRegularFile(pidFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return ResidentRecord.parse(SAFE_FS.readBoundedUtf8File(pidFile, MAX_PID_FILE_BYTES).trim());
    }

    static boolean isVerifiedProcessAlive(ResidentRecord record, AutostartConfig config) {
        if (record == null || record.pid() <= 0L || record.startEpochMillis() < 0L || record.executableName().isBlank()) {
            return false;
        }
        ProcessHandle handle = ProcessHandle.of(record.pid()).orElse(null);
        if (handle == null || !handle.isAlive()) {
            return false;
        }
        long actualStart = handle.info().startInstant().map(Instant::toEpochMilli).orElse(-1L);
        String actualCmd = handle.info().command().orElse("");
        if (actualStart != record.startEpochMillis() || actualCmd.isBlank()) {
            return false;
        }
        String actualName = executableFileName(Path.of(actualCmd));
        String expectedName = executableFileName(config.executablePath());
        return sameExecutableName(actualName, record.executableName()) && sameExecutableName(actualName, expectedName);
    }

    private static long resolveStartEpochMillis(long pid) {
        return ProcessHandle.of(pid)
            .flatMap(handle -> handle.info().startInstant())
            .map(Instant::toEpochMilli)
            .orElse(-1L);
    }

    private static String executableFileName(Path path) {
        return Objects.toString(path.getFileName(), "");
    }

    private static boolean sameExecutableName(String a, String b) {
        return normalizeExecutableName(a).equals(normalizeExecutableName(b));
    }

    private static String normalizeExecutableName(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.endsWith(".exe") ? lower.substring(0, lower.length() - 4) : lower;
    }

    static void closeLockQuietly(FileLock lock, FileChannel channel) {
        try {
            if (lock != null) {
                lock.release();
            }
        } catch (IOException ex) {
            LOG.debug("Ignoring watcher lock release failure during shutdown: {}", ex.getMessage());
        } finally {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ex) {
                    LOG.debug("Ignoring watcher lock channel close failure during shutdown: {}", ex.getMessage());
                }
            }
        }
    }

    record ResidentRecord(long pid, long startEpochMillis, String executableName) {

        String serialize() {
            return pid + "|" + startEpochMillis + "|" + executableName;
        }

        static ResidentRecord parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            int firstBar = raw.indexOf('|');
            if (firstBar <= 0) {
                // Legacy plain-PID files carry no start-time or executable identity -> fail closed against PID reuse.
                return null;
            }
            int secondBar = raw.indexOf('|', firstBar + 1);
            if (secondBar <= firstBar + 1 || secondBar >= raw.length() - 1) {
                return null;
            }
            try {
                long parsedPid = Long.parseLong(raw.substring(0, firstBar).trim());
                long parsedStart = Long.parseLong(raw.substring(firstBar + 1, secondBar).trim());
                String exec = raw.substring(secondBar + 1).trim();
                if (parsedPid <= 0L || parsedStart < 0L || exec.isEmpty()) {
                    return null;
                }
                return new ResidentRecord(parsedPid, parsedStart, exec);
            } catch (NumberFormatException ex) {
                return null;
            }
        }
    }

    public record LaunchOutcome(boolean startedNew, long pid) {
    }
}
