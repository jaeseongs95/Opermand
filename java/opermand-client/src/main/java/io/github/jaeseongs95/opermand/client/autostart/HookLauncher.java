package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.LongUnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.client.fs.PathLockTable;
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
    private static final SafeFilesystem SAFE_FS = SafeFilesystem.INSTANCE;
    private static final int MAX_PID_FILE_BYTES = 4_096;
    private static final PathLockTable IN_PROCESS_LOCKS = new PathLockTable();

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
        Objects.requireNonNull(pidFile, "pidFile");
        SAFE_FS.validatePathSyntax(pidFile);
        Path normalized = pidFile.toAbsolutePath().normalize();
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
        Path normalized = SAFE_FS.validateSafePath(Objects.requireNonNull(aliveLockFile, "aliveLockFile"));
        Path parent = Objects.requireNonNull(normalized.getParent(), "aliveLockFile parent");
        FileChannel channel = null;
        try {
            SAFE_FS.ensureOwnerDirectory(parent);
            SAFE_FS.rejectReparsePoint(normalized, false);
            channel = FileChannel.open(normalized, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            SAFE_FS.applyOwnerFilePermissions(normalized);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                closeLockQuietly(null, channel);
                return Optional.empty();
            }
            FileChannel heldChannel = channel;
            return Optional.of(() -> closeLockQuietly(lock, heldChannel));
        } catch (OverlappingFileLockException busy) {
            closeLockQuietly(null, channel);
            return Optional.empty();
        } catch (IOException ex) {
            closeLockQuietly(null, channel);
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
        Path safePidFile = SAFE_FS.validateSafePath(pidFile);
        Path safeWorkDir = SAFE_FS.validateSafePath(config.workingDirectory());
        Path aliveLock = SAFE_FS.validateSafePath(aliveLockPath(safePidFile));
        Path spawnLock = SAFE_FS.validateSafePath(spawnLockPath(safePidFile));
        Path parent = Objects.requireNonNull(safePidFile.getParent(), "PID file parent");

        if (Files.isDirectory(safePidFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UncheckedIOException(
                "Failed writing resident PID file: " + safePidFile,
                new IOException("PID path is a directory: " + safePidFile)
            );
        }

        ReentrantLock inProcessLock = IN_PROCESS_LOCKS.get(spawnLock);
        inProcessLock.lock();
        try {
            SAFE_FS.ensureOwnerDirectory(parent);
            SAFE_FS.rejectReparsePoint(aliveLock, false);
            SAFE_FS.rejectReparsePoint(spawnLock, false);
            try (FileChannel spawnChannel = FileChannel.open(spawnLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                FileLock spawnFileLock = spawnChannel.lock();
                try {
                    SAFE_FS.applyOwnerFilePermissions(spawnLock);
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
                        SAFE_FS.ensureOwnerDirectory(safeWorkDir);
                    } catch (UncheckedIOException ex) {
                        IOException cause = ex.getCause() != null ? ex.getCause() : new IOException(ex);
                        throw new UncheckedIOException("Failed creating resident working directory: " + safeWorkDir, cause);
                    }
                    long newPid = runner.spawnDetached(List.copyOf(command), safeWorkDir, preserveEnvKeys);
                    if (newPid <= 0) {
                        throw new IllegalStateException("spawnDetached returned invalid PID: " + newPid);
                    }
                    long startEpochMillis = startTimeResolver.applyAsLong(newPid);
                    String execName = executableFileName(config.executablePath());
                    SAFE_FS.writeAtomicFsync(safePidFile, new ResidentRecord(newPid, startEpochMillis, execName).serialize() + "\n");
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
        SAFE_FS.rejectReparsePoint(aliveLock, false);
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

    private static ResidentRecord readResidentRecord(Path pidFile) {
        if (!SAFE_FS.isSafeRegularFile(pidFile)) {
            return null;
        }
        return ResidentRecord.parse(io.github.jaeseongs95.opermand.client.BearerTokens.stripTrailingLineEndings(
            SAFE_FS.readBoundedUtf8File(pidFile, MAX_PID_FILE_BYTES)
        )).orElse(null);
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
            LOG.debug("Ignoring watcher lock release failure during shutdown", ex);
        } finally {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ex) {
                    LOG.debug("Ignoring watcher lock channel close failure during shutdown", ex);
                }
            }
        }
    }

    record ResidentRecord(long pid, long startEpochMillis, String executableName) {

        String serialize() {
            return pid + "|" + startEpochMillis + "|" + executableName;
        }

        static Optional<ResidentRecord> parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            int firstBar = raw.indexOf('|');
            if (firstBar <= 0) {
                // Legacy plain-PID files carry no start-time or executable identity -> fail closed against PID reuse.
                return Optional.empty();
            }
            int secondBar = raw.indexOf('|', firstBar + 1);
            if (secondBar <= firstBar + 1 || secondBar >= raw.length() - 1) {
                return Optional.empty();
            }
            try {
                long parsedPid = Long.parseLong(raw.substring(0, firstBar));
                long parsedStart = Long.parseLong(raw.substring(firstBar + 1, secondBar));
                String exec = raw.substring(secondBar + 1);
                if (parsedPid <= 0L || parsedStart < 0L || exec.isBlank()) {
                    return Optional.empty();
                }
                return Optional.of(new ResidentRecord(parsedPid, parsedStart, exec));
            } catch (NumberFormatException ex) {
                return Optional.empty();
            }
        }
    }

    public record LaunchOutcome(boolean startedNew, long pid) {
    }
}
