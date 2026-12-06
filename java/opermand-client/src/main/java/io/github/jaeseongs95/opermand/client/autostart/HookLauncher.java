package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * Ensures the client watcher process is running residually in the background without duplicating already-live instances.
 */
public final class HookLauncher {

    private final CommandRunner runner;
    private final LongPredicate processAliveCheck;

    public HookLauncher(CommandRunner runner) {
        this(runner, pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    HookLauncher(CommandRunner runner, LongPredicate processAliveCheck) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.processAliveCheck = Objects.requireNonNull(processAliveCheck, "processAliveCheck");
    }

    /**
     * Checks whether {@code pidFile} already points to a living process; if not, launches {@code config}
     * detached via {@link CommandRunner}, records its PID, and returns a launched status.
     */
    public LaunchOutcome ensureResident(AutostartConfig config, Path pidFile) {
        return ensureResident(config, pidFile, Set.of());
    }

    public LaunchOutcome ensureResident(AutostartConfig config, Path pidFile, Set<String> preserveEnvKeys) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(pidFile, "pidFile");
        Objects.requireNonNull(preserveEnvKeys, "preserveEnvKeys");
        Path safePidFile = pidFile.toAbsolutePath().normalize();
        rejectSymlinkOrJunctionChain(safePidFile);
        if (Files.isDirectory(safePidFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UncheckedIOException(
                "Failed writing resident PID file: " + safePidFile,
                new IOException("PID path is a directory: " + safePidFile)
            );
        }
        long existingPid = readValidPid(safePidFile);
        if (existingPid > 0 && processAliveCheck.test(existingPid)) {
            return new LaunchOutcome(false, existingPid);
        }
        List<String> command = new ArrayList<>();
        command.add(config.executablePath().toString());
        command.addAll(config.arguments());
        Path safeWorkDir = config.workingDirectory().toAbsolutePath().normalize();
        rejectSymlinkOrJunctionChain(safeWorkDir);
        try {
            Files.createDirectories(safeWorkDir);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed creating resident working directory: " + safeWorkDir, ex);
        }
        long newPid = runner.spawnDetached(List.copyOf(command), safeWorkDir, preserveEnvKeys);
        if (newPid <= 0) {
            throw new IllegalStateException("spawnDetached returned invalid PID: " + newPid);
        }
        writePidAtomically(safePidFile, newPid);
        return new LaunchOutcome(true, newPid);
    }

    private static void rejectSymlinkOrJunctionChain(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path cursor = normalized.getRoot();
        for (Path segment : normalized) {
            cursor = cursor == null ? segment : cursor.resolve(segment);
            try {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symlink or junction in path chain rejected: " + cursor);
                }
            } catch (NoSuchFileException missing) {
                Objects.requireNonNull(missing);
                break;
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed inspecting path chain segment: " + cursor, ex);
            }
        }
    }

    private static void writePidAtomically(Path safePidFile, long pid) {
        Path parent = Objects.requireNonNull(safePidFile.getParent(), "PID file parent");
        try {
            Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, safePidFile.getFileName().toString() + ".", ".tmp");
            try {
                Files.writeString(tmp, Long.toString(pid) + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
                Files.move(tmp, safePidFile, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing resident PID file: " + safePidFile, ex);
        }
    }

    private static long readValidPid(Path pidFile) {
        if (!Files.isRegularFile(pidFile, LinkOption.NOFOLLOW_LINKS)) {
            return -1L;
        }
        try {
            String raw = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return -1L;
            }
            return Long.parseLong(raw);
        } catch (IOException | NumberFormatException ex) {
            return -1L;
        }
    }

    public record LaunchOutcome(boolean startedNew, long pid) {
    }
}
