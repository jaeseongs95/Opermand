package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(pidFile, "pidFile");
        long existingPid = readValidPid(pidFile);
        if (existingPid > 0 && processAliveCheck.test(existingPid)) {
            return new LaunchOutcome(false, existingPid);
        }
        List<String> command = new ArrayList<>();
        command.add(config.executablePath().toString());
        command.addAll(config.arguments());
        try {
            Files.createDirectories(config.workingDirectory());
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed creating watcher working directory: " + config.workingDirectory(), ex);
        }
        long newPid = runner.spawnDetached(List.copyOf(command), config.workingDirectory());
        if (newPid <= 0) {
            throw new IllegalStateException("spawnDetached returned invalid PID: " + newPid);
        }
        writePid(pidFile, newPid);
        return new LaunchOutcome(true, newPid);
    }

    private static long readValidPid(Path pidFile) {
        if (!Files.isRegularFile(pidFile)) {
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

    private static void writePid(Path pidFile, long pid) {
        try {
            Path parent = pidFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(pidFile, Long.toString(pid) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing resident PID file: " + pidFile, ex);
        }
    }

    public record LaunchOutcome(boolean startedNew, long pid) {
    }
}
