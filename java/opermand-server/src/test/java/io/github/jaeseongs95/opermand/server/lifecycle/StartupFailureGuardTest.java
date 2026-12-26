package io.github.jaeseongs95.opermand.server.lifecycle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@VeridgerKind("UNIT")
class StartupFailureGuardTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4306")
    @Test
    @DisplayName("restores backup once with exit code 75 on first startup failure, then halts loop with exit code 78")
    void rollsBackOnceThenHaltsRestartLoop(@TempDir Path dir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(dir);
        Path envFile = Files.writeString(dir.resolve("opermand.env"), "BROKEN=true\n", StandardCharsets.UTF_8);
        Path backupFile = Files.writeString(dir.resolve("opermand.env.bak"), "BRIDGE_MCP_PORT=39124\n", StandardCharsets.UTF_8);

        guard.writePending(envFile, backupFile);
        assertThat(guard.hasPending()).isTrue();

        int firstCode = guard.handleStartupFailure(new IllegalStateException("bad config"));
        assertThat(firstCode).isEqualTo(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
        assertThat(Files.readString(envFile, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_MCP_PORT=39124\n");

        // Second consecutive failure must NOT loop infinitely
        int secondCode = guard.handleStartupFailure(new IllegalStateException("still broken"));
        assertThat(secondCode).isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4307")
    @Test
    @DisplayName("returns exit code 78 when no pending marker exists or marker is corrupted, and clears marker on healthy startup")
    void handlesMissingAndCorruptedMarker(@TempDir Path dir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(dir);
        assertThat(guard.hasPending()).isFalse();
        assertThat(guard.handleStartupFailure(new IllegalStateException("startup error")))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        Files.writeString(guard.markerPath(), "# comment\n\ncorrupted-content\n", StandardCharsets.UTF_8);
        assertThat(guard.handleStartupFailure(new IllegalStateException("startup error")))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        guard.writePending(dir.resolve("env"), dir.resolve("missing-backup"));
        assertThat(guard.handleStartupFailure(new IllegalStateException("missing backup")))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        guard.clearPendingOnHealthyStartup();
        assertThat(guard.hasPending()).isFalse();
        guard.clearPendingOnHealthyStartup(); // idempotent when already absent

        Files.writeString(guard.markerPath(), "corrupt-marker", StandardCharsets.UTF_8);
        guard.clearPendingOnHealthyStartup();
        assertThat(guard.hasPending()).isFalse();

        // Pending JAR marker prunes older .bak.* files when cleared on healthy startup
        Path jarDir = Files.createDirectories(dir.resolve("lib"));
        Path targetJar = Files.writeString(jarDir.resolve("opermand.jar"), "new-jar", StandardCharsets.UTF_8);
        Files.writeString(jarDir.resolve("opermand.jar.bak.100"), "b1", StandardCharsets.UTF_8);
        Files.writeString(jarDir.resolve("opermand.jar.bak.200"), "b2", StandardCharsets.UTF_8);
        Files.writeString(jarDir.resolve("opermand.jar.bak.300"), "b3", StandardCharsets.UTF_8);
        Path latestBak = Files.writeString(jarDir.resolve("opermand.jar.bak.400"), "b4", StandardCharsets.UTF_8);
        guard.writePending(targetJar, latestBak);
        guard.clearPendingOnHealthyStartup();
        assertThat(guard.hasPending()).isFalse();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.100"))).isFalse();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.200"))).isFalse();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.300"))).isTrue();
        assertThat(Files.exists(latestBak)).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4308")
    @Test
    @Tag("windows-only")
    @DisplayName("rejects unprivileged Windows NTFS junctions on pending marker target or backup ancestors")
    void rejectsWindowsJunctionInMarkerPaths(@TempDir Path dir) throws Exception {
        Path realDir = Files.createDirectories(dir.resolve("real"));
        Path target = Files.writeString(realDir.resolve("opermand.env"), "A=1", StandardCharsets.UTF_8);
        Path backup = Files.writeString(realDir.resolve("opermand.env.bak"), "A=0", StandardCharsets.UTF_8);
        Path junction = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createNtfsJunction(
            dir.resolve("junction-dir"),
            realDir
        );

        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("data"));
        assertThatThrownBy(() -> guard.writePending(junction.resolve("opermand.env"), backup))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> guard.writePending(target, junction.resolve("opermand.env.bak")))
            .isInstanceOf(UncheckedIOException.class);

        StartupFailureGuard junctionDataGuard = new StartupFailureGuard(junction);
        assertThat(junctionDataGuard.hasPending()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4309")
    @Test
    @DisplayName("rejects UNC, mixed-slash UNC, Win32 device, and reserved device paths in constructor and marker paths before OS I/O")
    void rejectsUncAndDevicePathsBeforeIo(@TempDir Path dir) {
        for (Path unsafePath : List.of(
            Path.of("\\\\127.0.0.1\\share\\opermand"),
            Path.of("\\/127.0.0.1/share/opermand"),
            Path.of("/\\127.0.0.1/share/opermand"),
            Path.of("\\\\.\\pipe\\opermand"),
            Path.of("\\\\?\\UNC\\127.0.0.1\\share\\opermand"),
            dir.resolve("CON"),
            dir.resolve("nul.txt")
        )) {
            assertThatThrownBy(() -> new StartupFailureGuard(unsafePath))
                .as("StartupFailureGuard(%s)", unsafePath)
                .isInstanceOf(UnsafeStorageException.class);
        }

        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("data"));
        Path localTarget = dir.resolve("opermand.env");
        assertThatThrownBy(() -> guard.writePending(Path.of("\\\\127.0.0.1\\share\\opermand.env"), localTarget))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> guard.writePending(localTarget, Path.of("\\\\127.0.0.1\\share\\opermand.env.bak")))
            .isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4310")
    @Test
    @DisplayName("atomicCopy streams multi-chunk backups over 64 KiB byte-for-byte and enforces byte limit with temp file cleanup")
    void atomicCopyStreamsMultiChunkAndCleansTempOnLimitExceeded(@TempDir Path dir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("data"));
        Path workDir = Files.createDirectories(dir.resolve("work"));
        Path target = workDir.resolve("opermand-server.jar");
        Path backup = workDir.resolve("opermand-server.jar.bak");

        byte[] originalTarget = "broken-release".getBytes(StandardCharsets.UTF_8);
        Files.write(target, originalTarget);

        // 200 KiB payload crosses the 64 KiB streaming buffer more than three times
        byte[] multiChunkBackup = new byte[200 * 1024 + 137];
        for (int i = 0; i < multiChunkBackup.length; i++) {
            multiChunkBackup[i] = (byte) ((i * 73 + 19) & 0xFF);
        }
        Files.write(backup, multiChunkBackup);

        guard.atomicCopy(backup, target, multiChunkBackup.length);
        assertThat(Files.readAllBytes(target)).isEqualTo(multiChunkBackup);
        try (Stream<Path> entries = Files.list(workDir)) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                .noneMatch(name -> name.contains(".rollback.tmp-"));
        }

        // Limit-exceeded backup must fail without modifying target and leave no rollback temp files behind
        Files.write(target, originalTarget);
        assertThatThrownBy(() -> guard.atomicCopy(backup, target, 100 * 1024))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("exceeds maximum allowed size");
        assertThat(Files.readAllBytes(target)).isEqualTo(originalTarget);
        try (Stream<Path> entries = Files.list(workDir)) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                .noneMatch(name -> name.contains(".rollback.tmp-"));
        }

        // Cleanup failure during rollback attaches suppressed exception without masking primary IOException
        java.util.List<Path> blockedTemps = new java.util.ArrayList<>();
        StartupFailureGuard failingCleanupGuard = new StartupFailureGuard(dir.resolve("data-suppressed")) {
            @Override
            void atomicMove(Path source, Path destination) throws IOException {
                Files.delete(source);
                Files.createDirectory(source);
                Files.writeString(source.resolve("blocker"), "keep", StandardCharsets.UTF_8);
                blockedTemps.add(source);
                throw new IOException("simulated atomic move failure");
            }
        };
        try {
            assertThatThrownBy(() -> failingCleanupGuard.atomicCopy(backup, target, multiChunkBackup.length))
                .isInstanceOf(IOException.class)
                .hasMessage("simulated atomic move failure")
                .satisfies(ex -> {
                    assertThat(ex.getSuppressed()).hasSize(1);
                    assertThat(ex.getSuppressed()[0]).isInstanceOf(java.nio.file.DirectoryNotEmptyException.class);
                });
        } finally {
            for (Path blocked : blockedTemps) {
                Files.deleteIfExists(blocked.resolve("blocker"));
                Files.deleteIfExists(blocked);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4311")
    @Test
    @DisplayName("writePending preserves primary atomicMove IOException and attaches cleanup IOException as suppressed")
    void writeMarkerPreservesPrimaryExceptionWhenCleanupAlsoFails(@TempDir Path dir) throws Exception {
        Path target = Files.writeString(dir.resolve("opermand.env"), "A=1\n", StandardCharsets.UTF_8);
        Path backup = Files.writeString(dir.resolve("opermand.env.bak"), "A=0\n", StandardCharsets.UTF_8);
        java.util.List<Path> blockedTemps = new java.util.ArrayList<>();
        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("marker-suppressed")) {
            @Override
            void atomicMove(Path source, Path destination) throws IOException {
                Files.delete(source);
                Files.createDirectory(source);
                Files.writeString(source.resolve("blocker"), "keep", StandardCharsets.UTF_8);
                blockedTemps.add(source);
                throw new IOException("simulated marker atomicMove failure");
            }
        };
        try {
            assertThatThrownBy(() -> guard.writePending(target, backup))
                .isInstanceOf(UncheckedIOException.class)
                .cause()
                .isInstanceOf(IOException.class)
                .hasMessage("simulated marker atomicMove failure")
                .satisfies(cause -> {
                    assertThat(cause.getSuppressed()).hasSize(1);
                    assertThat(cause.getSuppressed()[0]).isInstanceOf(java.nio.file.DirectoryNotEmptyException.class);
                });
        } finally {
            for (Path blocked : blockedTemps) {
                Files.deleteIfExists(blocked.resolve("blocker"));
                Files.deleteIfExists(blocked);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4312")
    @Test
    @DisplayName("pendingBackupPath returns normalized path for valid markers and empty for absent, corrupt, unsafe, or oversized markers")
    void pendingBackupPathHandlesAbsentValidCorruptAndOversizedMarkers(@TempDir Path dir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("guard"));
        assertThat(guard.pendingBackupPath()).isEmpty();

        Path target = Files.writeString(dir.resolve("opermand.env"), "A=1\n", StandardCharsets.UTF_8);
        Path backup = Files.writeString(dir.resolve("opermand.env.bak"), "A=0\n", StandardCharsets.UTF_8);
        guard.writePending(target, backup);
        assertThat(guard.pendingBackupPath()).contains(backup.toAbsolutePath().normalize());

        // Corrupted marker (missing fields) -> empty
        Files.writeString(guard.markerPath(), "target=only\n", StandardCharsets.UTF_8);
        assertThat(guard.pendingBackupPath()).isEmpty();

        // Non-numeric attempts -> empty
        Files.writeString(guard.markerPath(), "target=" + target + "\nbackup=" + backup + "\nattempts=abc\n", StandardCharsets.UTF_8);
        assertThat(guard.pendingBackupPath()).isEmpty();

        // Unsafe UNC backup path inside marker -> empty
        Files.writeString(guard.markerPath(), "target=" + target + "\nbackup=\\\\127.0.0.1\\share\\bak\nattempts=0\n", StandardCharsets.UTF_8);
        assertThat(guard.pendingBackupPath()).isEmpty();

        // Oversized marker exceeding 32 KiB -> IOException caught, returns empty
        Files.writeString(guard.markerPath(), "target=" + target + "\nbackup=" + backup + "\nattempts=0\n#" + "x".repeat(40_000) + "\n", StandardCharsets.UTF_8);
        assertThat(guard.pendingBackupPath()).isEmpty();

        // Normal atomicMove failure cleans up temporary marker file cleanly
        Path cleanDataDir = dir.resolve("marker-clean-fail");
        StartupFailureGuard cleanFailGuard = new StartupFailureGuard(cleanDataDir) {
            @Override
            void atomicMove(Path source, Path destination) throws IOException {
                throw new IOException("simulated move failure");
            }
        };
        assertThatThrownBy(() -> cleanFailGuard.writePending(target, backup))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class);
        try (Stream<Path> entries = Files.list(cleanDataDir)) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                .noneMatch(name -> name.contains(".tmp-"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4313")
    @Test
    @DisplayName("returns exit code 78 instead of throwing when rollback atomicCopy succeeds but marker update throws UncheckedIOException")
    void handleStartupFailureReturnsConfigErrorWhenMarkerUpdateThrowsUncheckedIo(@TempDir Path dir) throws IOException {
        Path dataDir = Files.createDirectories(dir.resolve("data"));
        Path target = Files.writeString(dir.resolve("opermand.env"), "BROKEN=true\n", StandardCharsets.UTF_8);
        Path backup = Files.writeString(dir.resolve("opermand.env.bak"), "GOOD=true\n", StandardCharsets.UTF_8);
        StartupFailureGuard seedGuard = new StartupFailureGuard(dataDir);
        seedGuard.writePending(target, backup);

        StartupFailureGuard failingMarkerGuard = new StartupFailureGuard(dataDir) {
            @Override
            void atomicMove(Path source, Path destination) throws IOException {
                if (destination.equals(markerPath())) {
                    throw new IOException("simulated marker update failure");
                }
                super.atomicMove(source, destination);
            }
        };

        int exitStatus = failingMarkerGuard.handleStartupFailure(new IllegalStateException("bad config"));
        assertThat(exitStatus).isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("GOOD=true\n");
        try (Stream<Path> entries = Files.list(dataDir)) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                .noneMatch(name -> name.contains(".tmp-"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4314")
    @Test
    @DisplayName("rejects malformed UTF-8 pending markers and paths containing CR or LF")
    void rejectsMalformedUtf8MarkerAndLineBreakPaths(@TempDir Path dir) throws Exception {
        Path dataDir = Files.createDirectories(dir.resolve("utf8-data"));
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        Files.write(guard.markerPath(), new byte[] {'t', 'a', 'r', 'g', 'e', 't', '=', (byte) 0xC3, (byte) 0x28, '\n'});
        assertThat(guard.pendingBackupPath()).isEmpty();
        assertThat(guard.handleStartupFailure(new IllegalStateException("bad config")))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Path nlTarget = dir.resolve("env\ninjected");
            Path okBackup = Files.writeString(dir.resolve("ok.bak"), "GOOD=true\n", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> guard.writePending(nlTarget, okBackup))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("line breaks");
        }
    }
}
