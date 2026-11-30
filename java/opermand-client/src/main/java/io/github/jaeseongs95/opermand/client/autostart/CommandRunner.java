package io.github.jaeseongs95.opermand.client.autostart;

import java.nio.file.Path;
import java.util.List;

/**
 * Port abstracting OS command invocation and detached background launches so {@code opermand-client}
 * stays free of direct {@code ProcessBuilder} / {@code Runtime.exec} calls (ArchUnit rule A-PROCESS).
 */
public interface CommandRunner {

    CommandResult run(List<String> command);

    long spawnDetached(List<String> command, Path workingDirectory);

    record CommandResult(int exitCode, String stdout, String stderr) {
    }
}
