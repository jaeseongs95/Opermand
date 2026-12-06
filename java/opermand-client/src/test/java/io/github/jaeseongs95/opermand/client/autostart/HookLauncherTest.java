package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HookLauncherTest {

    @Test
    @DisplayName("HookLauncher spawns detached resident when PID missing/dead/corrupt and reuses live PID")
    void ensureResidentStartsOnceAndReusesLiveInstance(@TempDir Path tempDir) throws Exception {
        Path pidFile = tempDir.resolve("run/watcher.pid");
        Path exe = tempDir.resolve("bin/node").toAbsolutePath();
        AutostartConfig config = new AutostartConfig("opermand-watch", exe, List.of("watch.mjs"), tempDir.toAbsolutePath(), tempDir.toAbsolutePath());

        AtomicInteger spawns = new AtomicInteger();
        CommandRunner runner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                return new CommandResult(0, "", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                assertThat(workingDirectory).isEqualTo(config.workingDirectory());
                return 5000L + spawns.incrementAndGet();
            }
        };

        HookLauncher launcher = new HookLauncher(runner, pid -> pid == 5001L);

        HookLauncher.LaunchOutcome first = launcher.ensureResident(config, pidFile);
        assertThat(first.startedNew()).isTrue();
        assertThat(first.pid()).isEqualTo(5001L);
        assertThat(Files.readString(pidFile, StandardCharsets.UTF_8).trim()).isEqualTo("5001");

        HookLauncher.LaunchOutcome reused = launcher.ensureResident(config, pidFile);
        assertThat(reused.startedNew()).isFalse();
        assertThat(reused.pid()).isEqualTo(5001L);
        assertThat(spawns.get()).isEqualTo(1);

        // Dead or corrupt PID restarts a fresh resident instance
        Files.writeString(pidFile, "not-a-pid", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome restarted = launcher.ensureResident(config, pidFile);
        assertThat(restarted.startedNew()).isTrue();
        assertThat(restarted.pid()).isEqualTo(5002L);
        assertThat(spawns.get()).isEqualTo(2);

        HookLauncher badLauncher = new HookLauncher(new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                return new CommandResult(0, "", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                return 0L;
            }
        });
        assertThatThrownBy(() -> badLauncher.ensureResident(config, tempDir.resolve("bad.pid")))
            .isInstanceOf(IllegalStateException.class);

        // Blank PID file and stale non-live positive PID both trigger a fresh spawn
        Files.writeString(pidFile, "   \n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome fromBlank = launcher.ensureResident(config, pidFile);
        assertThat(fromBlank.startedNew()).isTrue();
        assertThat(fromBlank.pid()).isEqualTo(5003L);

        Files.writeString(pidFile, "9999\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome fromDead = launcher.ensureResident(config, pidFile);
        assertThat(fromDead.startedNew()).isTrue();
        assertThat(fromDead.pid()).isEqualTo(5004L);

        // Writing PID into a path occupied by a directory throws UncheckedIOException
        Path dirAsPid = tempDir.resolve("pid-is-dir");
        Files.createDirectories(dirAsPid);
        assertThatThrownBy(() -> launcher.ensureResident(config, dirAsPid))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("Failed writing resident PID file");

        // Non-existent workingDirectory is created before spawning detached process
        Path freshWorkDir = tempDir.resolve("fresh-inbox-dir").toAbsolutePath();
        assertThat(Files.exists(freshWorkDir)).isFalse();
        AutostartConfig freshCfg = new AutostartConfig("opermand-watch-fresh", exe, List.of("watch.mjs"), tempDir.toAbsolutePath(), freshWorkDir);
        HookLauncher freshLauncher = new HookLauncher(new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                assertThat(Files.isDirectory(workingDirectory)).isTrue();
                return 6001L;
            }
        });
        assertThat(freshLauncher.ensureResident(freshCfg, freshWorkDir.resolve("watchers/w.pid")).pid()).isEqualTo(6001L);

        // Regular file passed as workingDirectory fails cleanly with UncheckedIOException
        Path fileAsWorkDir = tempDir.resolve("file-as-workdir");
        Files.writeString(fileAsWorkDir, "not-a-dir", StandardCharsets.UTF_8);
        AutostartConfig badWorkDirCfg = new AutostartConfig("opermand-watch-bad", exe, List.of("watch.mjs"), tempDir.toAbsolutePath(), fileAsWorkDir);
        assertThatThrownBy(() -> launcher.ensureResident(badWorkDirCfg, tempDir.resolve("bad-wd.pid")))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("working directory");

        // Windows NTFS junction ancestor for PID file is rejected fail-closed without writing outside boundary
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            Path outside = tempDir.resolve("outside-pid-dir");
            Files.createDirectories(outside);
            Path junc = tempDir.resolve("pid-junc");
            Process proc = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junc.toString(), outside.toString())
                .redirectErrorStream(true).start();
            assertThat(proc.waitFor()).isZero();
            try {
                assertThatThrownBy(() -> launcher.ensureResident(config, junc.resolve("resident.pid")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("junction");
            } finally {
                Files.deleteIfExists(junc);
            }
        }
    }
}
