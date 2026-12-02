package io.github.jaeseongs95.opermand.client.autostart;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Default {@link CommandRunner} executing OS service/autostart registration commands ({@code reg.exe}, {@code systemctl}).
 */
public final class ProcessCommandRunner implements CommandRunner {

    private static final long TIMEOUT_SECONDS = 15L;

    @Override
    public CommandResult run(List<String> command) {
        Objects.requireNonNull(command, "command");
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        try {
            Process process = new ProcessBuilder(command).start();
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IllegalStateException("Command timed out after " + TIMEOUT_SECONDS + "s: " + command.get(0));
            }
            return new CommandResult(process.exitValue(), stdout, stderr);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed running command: " + command.get(0), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted running command: " + command.get(0), ex);
        }
    }

    @Override
    public long spawnDetached(List<String> command, Path workingDirectory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workingDirectory.toFile());
            pb.redirectInput(ProcessBuilder.Redirect.from(nullDevice()));
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            return pb.start().pid();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed spawning detached process: " + command.get(0), ex);
        }
    }

    private static File nullDevice() {
        return new File("/dev/null").exists() ? new File("/dev/null") : new File("NUL");
    }
}
