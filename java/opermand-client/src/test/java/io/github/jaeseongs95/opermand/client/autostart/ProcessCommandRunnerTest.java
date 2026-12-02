package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessCommandRunnerTest {

    @Test
    @DisplayName("executes commands, captures output and non-zero exits, spawns detached processes, and rejects invalid arguments")
    void exercisesProcessExecutionAndErrorHandling(@TempDir Path workDir) {
        ProcessCommandRunner runner = new ProcessCommandRunner();
        String javaExe = ProcessHandle.current().info().command().orElseThrow();

        CommandRunner.CommandResult ok = runner.run(List.of(javaExe, "-version"));
        assertThat(ok.exitCode()).isZero();
        assertThat(ok.stderr() + ok.stdout()).containsIgnoringCase("version");

        CommandRunner.CommandResult badFlag = runner.run(List.of(javaExe, "--invalid-opermand-test-flag"));
        assertThat(badFlag.exitCode()).isNotZero();

        long pid = runner.spawnDetached(List.of(javaExe, "-version"), workDir);
        assertThat(pid).isPositive();
        ProcessHandle.of(pid).ifPresent(ph -> ph.onExit().orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());

        assertThatThrownBy(() -> runner.run(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.spawnDetached(List.of(), workDir)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(List.of("nonexistent-opermand-binary-9e8d7c6b")))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> runner.spawnDetached(List.of("nonexistent-opermand-binary-9e8d7c6b"), workDir))
            .isInstanceOf(UncheckedIOException.class);
    }
}
