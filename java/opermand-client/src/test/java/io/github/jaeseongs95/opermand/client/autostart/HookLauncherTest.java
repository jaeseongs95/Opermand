package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HookLauncherTest {

    @Test
    @DisplayName("HookLauncher verifies structured identity, resists PID reuse, respects kernel alive locks, and serializes concurrent launches")
    void ensureResidentStartsOnceResistsPidReuseAndSerializesConcurrency(@TempDir Path tempDir) throws Exception {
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

        HookLauncher launcher = new HookLauncher(
            runner,
            (rec, cfg) -> rec.pid() == 5001L && rec.startEpochMillis() == 1700000001000L && "node".equals(rec.executableName()),
            pid -> 1700000000000L + (pid - 5000L) * 1000L
        );

        HookLauncher.LaunchOutcome first = launcher.ensureResident(config, pidFile);
        assertThat(first.startedNew()).isTrue();
        assertThat(first.pid()).isEqualTo(5001L);
        assertThat(Files.readString(pidFile, StandardCharsets.UTF_8).trim()).isEqualTo("5001|1700000001000|node");

        HookLauncher.LaunchOutcome reused = launcher.ensureResident(config, pidFile);
        assertThat(reused.startedNew()).isFalse();
        assertThat(reused.pid()).isEqualTo(5001L);
        assertThat(spawns.get()).isEqualTo(1);

        // Corrupt or legacy plain-PID files cannot suppress relaunch (defeats OS PID reuse).
        Files.writeString(pidFile, "not-a-pid", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome restarted = launcher.ensureResident(config, pidFile);
        assertThat(restarted.startedNew()).isTrue();
        assertThat(restarted.pid()).isEqualTo(5002L);
        assertThat(spawns.get()).isEqualTo(2);

        Files.writeString(pidFile, "5001\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome fromPlainPid = launcher.ensureResident(config, pidFile);
        assertThat(fromPlainPid.startedNew()).isTrue();
        assertThat(fromPlainPid.pid()).isEqualTo(5003L);

        // Default production launcher MUST NOT be fooled by an unrelated live OS PID (e.g. current JVM PID).
        AtomicInteger defaultSpawns = new AtomicInteger();
        HookLauncher prodLauncher = new HookLauncher(new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                return 7000L + defaultSpawns.incrementAndGet();
            }
        });
        long unrelatedLivePid = ProcessHandle.current().pid();
        Path reusePidFile = tempDir.resolve("reuse/watch.pid");
        Files.createDirectories(reusePidFile.getParent());
        Files.writeString(reusePidFile, unrelatedLivePid + "\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome afterPlainReuse = prodLauncher.ensureResident(config, reusePidFile);
        assertThat(afterPlainReuse.startedNew()).isTrue();
        assertThat(defaultSpawns.get()).isEqualTo(1);

        // Even a forged structured record with the current live PID but wrong start time or executable is rejected.
        Files.writeString(reusePidFile, unrelatedLivePid + "|12345|node\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome afterMismatchedStart = prodLauncher.ensureResident(config, reusePidFile);
        assertThat(afterMismatchedStart.startedNew()).isTrue();
        assertThat(defaultSpawns.get()).isEqualTo(2);

        long currentStartMs = ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli();
        Files.writeString(reusePidFile, unrelatedLivePid + "|" + currentStartMs + "|node\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome afterMismatchedExe = prodLauncher.ensureResident(config, reusePidFile);
        assertThat(afterMismatchedExe.startedNew()).isTrue();
        assertThat(defaultSpawns.get()).isEqualTo(3);

        // Holding the OS kernel alive lock prevents duplicate spawn even if the PID file is absent or corrupt.
        Path kernelPidFile = tempDir.resolve("kernel/watch.pid");
        Path aliveLockPath = HookLauncher.aliveLockPath(kernelPidFile);
        Optional<HookLauncher.WatcherLock> held = HookLauncher.tryAcquireWatcherAliveLock(aliveLockPath);
        assertThat(held).isPresent();
        try (HookLauncher.WatcherLock heldLock = held.orElseThrow()) {
            assertThat(heldLock).isNotNull();
            assertThat(HookLauncher.tryAcquireWatcherAliveLock(aliveLockPath)).isEmpty();
            HookLauncher.LaunchOutcome whileLocked = prodLauncher.ensureResident(config, kernelPidFile);
            assertThat(whileLocked.startedNew()).isFalse();
            assertThat(defaultSpawns.get()).isEqualTo(3);
        }
        // Once the kernel alive lock is released, ensureResident spawns cleanly.
        HookLauncher.LaunchOutcome afterUnlock = prodLauncher.ensureResident(config, kernelPidFile);
        assertThat(afterUnlock.startedNew()).isTrue();
        assertThat(defaultSpawns.get()).isEqualTo(4);

        // Concurrent ensureResident calls serialize cleanly so only one process is spawned.
        Path concPidFile = tempDir.resolve("conc/watch.pid");
        AtomicInteger concSpawns = new AtomicInteger();
        HookLauncher concLauncher = new HookLauncher(
            new CommandRunner() {
                @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return 8000L + concSpawns.incrementAndGet();
                }
            },
            (rec, cfg) -> rec.pid() == 8001L && rec.startEpochMillis() == 1700000009000L,
            pid -> 1700000009000L
        );
        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HookLauncher.LaunchOutcome>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                    return concLauncher.ensureResident(config, concPidFile);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            int startedCount = 0;
            for (Future<HookLauncher.LaunchOutcome> f : futures) {
                HookLauncher.LaunchOutcome out = f.get(10, TimeUnit.SECONDS);
                if (out.startedNew()) {
                    startedCount++;
                }
                assertThat(out.pid()).isEqualTo(8001L);
            }
            assertThat(startedCount).isEqualTo(1);
            assertThat(concSpawns.get()).isEqualTo(1);
        }

        // Invalid PID from spawnDetached throws IllegalStateException
        HookLauncher badLauncher = new HookLauncher(new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) { return 0L; }
        });
        assertThatThrownBy(() -> badLauncher.ensureResident(config, tempDir.resolve("bad.pid")))
            .isInstanceOf(IllegalStateException.class);

        // Blank PID file and stale non-live positive PID both trigger a fresh spawn
        Files.writeString(pidFile, "   \n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome fromBlank = launcher.ensureResident(config, pidFile);
        assertThat(fromBlank.startedNew()).isTrue();
        assertThat(fromBlank.pid()).isEqualTo(5004L);

        Files.writeString(pidFile, "9999|1700000099000|node\n", StandardCharsets.UTF_8);
        HookLauncher.LaunchOutcome fromDead = launcher.ensureResident(config, pidFile);
        assertThat(fromDead.startedNew()).isTrue();
        assertThat(fromDead.pid()).isEqualTo(5005L);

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

        // Symlink / NTFS junction ancestor for PID file is rejected fail-closed on both POSIX and Windows
        Path outside = tempDir.resolve("outside-pid-dir");
        Files.createDirectories(outside);
        Path linkDir = tempDir.resolve("pid-link");
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            Process proc = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", linkDir.toString(), outside.toString())
                .redirectErrorStream(true).start();
            assertThat(proc.waitFor()).isZero();
        } else {
            Files.createSymbolicLink(linkDir, outside);
        }
        try {
            assertThatThrownBy(() -> launcher.ensureResident(config, linkDir.resolve("resident.pid")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("junction");
            assertThatThrownBy(() -> HookLauncher.tryAcquireWatcherAliveLock(linkDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("junction");
        } finally {
            Files.deleteIfExists(linkDir);
        }

        // ResidentRecord.parse rejects malformed, negative, and missing-field records fail-closed
        assertThat(HookLauncher.ResidentRecord.parse(null)).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("5001|12345")).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("5001|12345|")).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("abc|12345|node")).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("-5|12345|node")).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("5001|-1|node")).isNull();
        assertThat(HookLauncher.ResidentRecord.parse("5001|12345|   ")).isNull();

        // isVerifiedProcessAlive accepts matching current JVM process (with .exe normalization) and rejects invalid/dead records
        Path currentCmd = Path.of(ProcessHandle.current().info().command().orElseThrow());
        String currentExeName = currentCmd.getFileName().toString();
        AutostartConfig matchingCurrentCfg = new AutostartConfig("self-check", currentCmd, List.of(), tempDir.toAbsolutePath(), tempDir.toAbsolutePath());
        HookLauncher.ResidentRecord matchingRecord = new HookLauncher.ResidentRecord(unrelatedLivePid, currentStartMs, currentExeName);
        assertThat(HookLauncher.isVerifiedProcessAlive(matchingRecord, matchingCurrentCfg)).isTrue();
        assertThat(HookLauncher.isVerifiedProcessAlive(null, matchingCurrentCfg)).isFalse();
        assertThat(HookLauncher.isVerifiedProcessAlive(new HookLauncher.ResidentRecord(0L, currentStartMs, currentExeName), matchingCurrentCfg)).isFalse();
        assertThat(HookLauncher.isVerifiedProcessAlive(new HookLauncher.ResidentRecord(unrelatedLivePid, -1L, currentExeName), matchingCurrentCfg)).isFalse();
        assertThat(HookLauncher.isVerifiedProcessAlive(new HookLauncher.ResidentRecord(unrelatedLivePid, currentStartMs, "   "), matchingCurrentCfg)).isFalse();
        assertThat(HookLauncher.isVerifiedProcessAlive(matchingRecord, config)).isFalse();
        assertThat(HookLauncher.isVerifiedProcessAlive(new HookLauncher.ResidentRecord(999_999_999L, currentStartMs, currentExeName), matchingCurrentCfg)).isFalse();

        // Directory occupying alive-lock path is rejected fail-closed
        Path dirAsAliveLock = tempDir.resolve("alive-is-dir");
        Files.createDirectories(dirAsAliveLock);
        assertThatThrownBy(() -> HookLauncher.tryAcquireWatcherAliveLock(dirAsAliveLock))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("non-regular");

        // Regular file occupying parent directory fails cleanly with UncheckedIOException
        Path fileAsParent = tempDir.resolve("file-as-parent");
        Files.writeString(fileAsParent, "x", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> HookLauncher.tryAcquireWatcherAliveLock(fileAsParent.resolve("w.alive")))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> launcher.ensureResident(config, fileAsParent.resolve("w.pid")))
            .isInstanceOf(UncheckedIOException.class);

        // Real cross-process OS kernel FileLock blocks both tryAcquireWatcherAliveLock and ensureResident
        Path crossPidFile = tempDir.resolve("cross-proc/watch.pid");
        Path crossLockPath = HookLauncher.aliveLockPath(crossPidFile);
        Process holder = new ProcessBuilder(
            currentCmd.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            CrossProcessAliveLockHolder.class.getName(),
            crossLockPath.toString()
        ).redirectErrorStream(true).start();
        try {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8)
            )) {
                assertThat(reader.readLine()).isEqualTo("LOCKED");
                assertThat(HookLauncher.tryAcquireWatcherAliveLock(crossLockPath)).isEmpty();
                int spawnsBeforeCross = defaultSpawns.get();
                HookLauncher.LaunchOutcome blockedByOtherProcess = prodLauncher.ensureResident(config, crossPidFile);
                assertThat(blockedByOtherProcess.startedNew()).isFalse();
                assertThat(defaultSpawns.get()).isEqualTo(spawnsBeforeCross);
                holder.getOutputStream().write("RELEASE\n".getBytes(StandardCharsets.UTF_8));
                holder.getOutputStream().flush();
            }
            assertThat(holder.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(holder.exitValue()).isZero();
        } finally {
            holder.destroyForcibly();
        }
        HookLauncher.LaunchOutcome afterCrossRelease = prodLauncher.ensureResident(config, crossPidFile);
        assertThat(afterCrossRelease.startedNew()).isTrue();
    }

    public static final class CrossProcessAliveLockHolder {
        public static void main(String[] args) throws Exception {
            Path lockPath = Path.of(args[0]);
            try (HookLauncher.WatcherLock lock = HookLauncher.tryAcquireWatcherAliveLock(lockPath).orElseThrow()) {
                assertThat(lock).isNotNull();
                System.out.println("LOCKED");
                System.out.flush();
                System.in.read();
            }
        }
    }
}
