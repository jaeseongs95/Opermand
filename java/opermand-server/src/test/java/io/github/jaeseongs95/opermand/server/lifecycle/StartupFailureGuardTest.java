package io.github.jaeseongs95.opermand.server.lifecycle;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StartupFailureGuardTest {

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

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("rejects unprivileged Windows NTFS junctions (mklink /J) on pending marker target or backup ancestors")
    void rejectsWindowsJunctionInMarkerPaths(@TempDir Path dir) throws Exception {
        Path realDir = Files.createDirectories(dir.resolve("real"));
        Path target = Files.writeString(realDir.resolve("opermand.env"), "A=1", StandardCharsets.UTF_8);
        Path backup = Files.writeString(realDir.resolve("opermand.env.bak"), "A=0", StandardCharsets.UTF_8);
        Path junction = dir.resolve("junction-dir");
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), realDir.toString())
            .redirectErrorStream(true)
            .start();
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isZero();

        StartupFailureGuard guard = new StartupFailureGuard(dir.resolve("data"));
        assertThatThrownBy(() -> guard.writePending(junction.resolve("opermand.env"), backup))
            .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> guard.writePending(target, junction.resolve("opermand.env.bak")))
            .isInstanceOf(UncheckedIOException.class);
    }
}
