package io.github.jaeseongs95.opermand.client.autostart;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Port abstracting OS command invocation and detached background launches so {@code opermand-client}
 * stays free of direct {@code ProcessBuilder} / {@code Runtime.exec} calls (ArchUnit rule A-PROCESS).
 */
public interface CommandRunner {

    CommandResult run(List<String> command);

    default CommandResult run(List<String> command, Set<String> preserveEnvKeys) {
        return run(command);
    }

    /**
     * Runs an internal Antigravity host-wake command while preserving strictly the four explicit
     * Antigravity connection keys alongside the base OS/runtime allowlist. External callers and
     * {@link #run(List, Set)} cannot bypass {@code ANTIGRAVITY_*} scrubbing.
     */
    default CommandResult runForAntigravityWake(List<String> command) {
        return run(command);
    }

    long spawnDetached(List<String> command, Path workingDirectory);

    default long spawnDetached(List<String> command, Path workingDirectory, Set<String> preserveEnvKeys) {
        return spawnDetached(command, workingDirectory);
    }

    record CommandResult(int exitCode, String stdout, String stderr) {
    }
}
