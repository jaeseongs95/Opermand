package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseUpdatePort.SelfUpdateResult;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

class PortalReleaseUpdaterTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T05:00:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("downloads pinned Boot JAR, verifies SHA-256 and manifest, writes rollback marker, swaps JAR, and schedules exit-75 restart")
    void stagesVerifiesAndSchedulesRestartOnValidRelease(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), "old-jar-bytes".getBytes(StandardCharsets.UTF_8));
        byte[] newJarBytes = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String newSha = StreamDigest.sha256().update(newJarBytes).finishSha256().hex();
        String checksums = newSha + "  opermand-server.jar\n";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/download/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, checksums.getBytes(StandardCharsets.UTF_8)));
        server.createContext("/download/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, newJarBytes));
        server.start();
        try {
            AtomicReference<RestartReason> requestedReason = new AtomicReference<>();
            StartupFailureGuard guard = new StartupFailureGuard(dataDir);
            PortalReleaseUpdater updater = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> {
                    requestedReason.set(reason);
                    return new RestartOutcome.Accepted(75, reason);
                },
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                immediateScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                currentJar,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/download/")
            );

            assertThat(updater.capability().supported()).isTrue();
            SelfUpdateResult result = updater.triggerUpdate("v3.4.0");
            assertThat(result.status()).isEqualTo("RESTARTING");
            assertThat(result.fromVersion()).isEqualTo("3.3.0");
            assertThat(result.toVersion()).isEqualTo("3.4.0");
            assertThat(result.restartScheduled()).isTrue();
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(newJarBytes);
            assertThat(Files.exists(jarDir.resolve("opermand.jar.bak." + FIXED_CLOCK.instant().getEpochSecond()))).isTrue();
            assertThat(guard.hasPending()).isTrue();
            assertThat(requestedReason.get()).isEqualTo(RestartReason.RELEASE_UPGRADE);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("rejects checksum mismatch, corrupt/non-Boot JAR, untrusted redirects, downgrades, busy gates, and unsupervised runs")
    void enforcesAllSecurityAndOperationalGuards(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        byte[] origBytes = "original-jar-content".getBytes(StandardCharsets.UTF_8);
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), origBytes);

        byte[] badBootJar = buildSyntheticBootJar("com.example.UntrustedMain");
        String badBootSha = StreamDigest.sha256().update(badBootJar).finishSha256().hex();
        byte[] realJar = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bad-sha/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, ("0".repeat(64) + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/bad-sha/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, realJar));
        server.createContext("/bad-jar/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (badBootSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/bad-jar/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, badBootJar));
        server.createContext("/ssrf/v3.4.0/SHA256SUMS.txt", ex -> {
            ex.getResponseHeaders().add("Location", "https://evil.attacker.example/SHA256SUMS.txt");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            StartupFailureGuard guard = new StartupFailureGuard(dataDir);

            // 1. SHA-256 mismatch
            PortalReleaseUpdater badSha = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/");
            assertThatThrownBy(() -> badSha.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_CHECKSUM_MISMATCH"));
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(origBytes);
            assertThat(guard.hasPending()).isFalse();

            // 2. Invalid Boot manifest Start-Class
            PortalReleaseUpdater badManifest = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-jar/");
            assertThatThrownBy(() -> badManifest.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(origBytes);

            // 3. Untrusted redirect host rejected
            PortalReleaseUpdater ssrf = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/ssrf/");
            assertThatThrownBy(() -> ssrf.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_HOST_REJECTED"));

            // 4. Downgrade/no-update rejected
            PortalReleaseUpdater downgrade = updater(
                refresh -> new ReleaseCheckPort.ReleaseStatusView("3.3.0", "3.2.0", false, "up_to_date", ReleaseCheckPort.DEFAULT_RELEASE_URL, null, 1L),
                List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/"
            );
            assertThatThrownBy(() -> downgrade.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).status()).isEqualTo(HttpStatus.CONFLICT));

            // 5. Busy blocker refused before download
            RestartBlocker busy = new RestartBlocker() {
                @Override
                public String blockerName() {
                    return "running-operations";
                }

                @Override
                public boolean isBusy() {
                    return true;
                }
            };
            PortalReleaseUpdater gated = updater(refresh -> available("3.3.0", "3.4.0"), List.of(busy), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/");
            assertThatThrownBy(() -> gated.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RESTART_BUSY"));

            // 6. Unsupervised runtime without target override reports NO_SUPERVISOR
            PortalReleaseUpdater unsupervised = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.NONE, guard, null, base + "/bad-sha/");
            assertThat(unsupervised.capability().supported()).isFalse();
            assertThat(unsupervised.capability().reason()).isEqualTo("NO_SUPERVISOR");
            assertThatThrownBy(() -> unsupervised.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("NO_SUPERVISOR"));

            // 7. Windows service & invalid/non-jar targets
            PortalReleaseUpdater winSvc = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.WINDOWS_SERVICE, guard, null, base + "/bad-sha/");
            assertThat(winSvc.capability().reason()).isEqualTo("WINDOWS_SERVICE_MANUAL_UPDATE");

            Path txtFile = Files.writeString(jarDir.resolve("not-a-jar.txt"), "x", StandardCharsets.UTF_8);
            PortalReleaseUpdater nonJar = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, txtFile, base + "/bad-sha/");
            assertThat(nonJar.capability().reason()).isEqualTo("TARGET_JAR_NOT_RESOLVED");

            // 8. expectedTag mismatch -> RELEASE_VERSION_CHANGED
            PortalReleaseUpdater tagMismatch = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/");
            assertThatThrownBy(() -> tagMismatch.triggerUpdate("v3.5.0"))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_VERSION_CHANGED"));

            // 9. Missing upstream checksums (404) -> RELEASE_DOWNLOAD_FAILED
            PortalReleaseUpdater missingAsset = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/missing/");
            assertThatThrownBy(() -> missingAsset.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));

            // 10. Non-zip JAR bytes with matching SHA-256 -> RELEASE_JAR_INVALID
            byte[] corruptJar = "not-a-zip-archive".getBytes(StandardCharsets.UTF_8);
            String corruptSha = StreamDigest.sha256().update(corruptJar).finishSha256().hex();
            server.createContext("/corrupt/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (corruptSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
            server.createContext("/corrupt/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, corruptJar));
            PortalReleaseUpdater corrupt = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/corrupt/");
            assertThatThrownBy(() -> corrupt.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));

            // 11. Checksum parsing edge cases
            String validHex = "a".repeat(64);
            assertThat(PortalReleaseUpdater.parseExpectedSha256("# comment\n\nshortline\n" + validHex + "notspace\n" + validHex + "   \n" + validHex + "  *dist/opermand-server.jar\n", "opermand-server.jar")).hasSize(32);
            assertThatThrownBy(() -> PortalReleaseUpdater.parseExpectedSha256(" ", "opermand-server.jar"))
                .isInstanceOf(AdminApiException.class);
            assertThatThrownBy(() -> PortalReleaseUpdater.parseExpectedSha256(validHex + "  other.jar\n", "opermand-server.jar"))
                .isInstanceOf(AdminApiException.class);
            assertThatThrownBy(() -> PortalReleaseUpdater.parseExpectedSha256(validHex + "  opermand-server.jar\n" + validHex + "  ./opermand-server.jar\n", "opermand-server.jar"))
                .isInstanceOf(AdminApiException.class);

            // 12. Same-host redirect loop (>3 hops) and 302 missing Location -> RELEASE_DOWNLOAD_FAILED
            server.createContext("/loop/v3.4.0/SHA256SUMS.txt", ex -> {
                ex.getResponseHeaders().add("Location", base + "/loop/v3.4.0/SHA256SUMS.txt");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            PortalReleaseUpdater loopUpdater = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/loop/");
            assertThatThrownBy(() -> loopUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));

            server.createContext("/noloc/v3.4.0/SHA256SUMS.txt", ex -> {
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            PortalReleaseUpdater noLocUpdater = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/noloc/");
            assertThatThrownBy(() -> noLocUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));

            // 13. Oversize checksums payload (> 64 KiB) -> RELEASE_ASSET_TOO_LARGE
            byte[] hugeChecksums = "a".repeat(70 * 1024).getBytes(StandardCharsets.UTF_8);
            server.createContext("/huge-sum/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, hugeChecksums));
            PortalReleaseUpdater hugeSumUpdater = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/huge-sum/");
            assertThatThrownBy(() -> hugeSumUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_ASSET_TOO_LARGE"));

            // 14. Same-host valid 302 redirect succeeds & JAR missing MANIFEST.MF is rejected
            byte[] noManifestZip = buildZipWithoutManifest();
            String noManifestSha = StreamDigest.sha256().update(noManifestZip).finishSha256().hex();
            server.createContext("/redir/v3.4.0/SHA256SUMS.txt", ex -> {
                ex.getResponseHeaders().add("Location", "/redir-target/SHA256SUMS.txt");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            server.createContext("/redir-target/SHA256SUMS.txt", ex -> respond(ex, 200, (noManifestSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
            server.createContext("/redir/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, noManifestZip));
            PortalReleaseUpdater noManifestUpdater = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/redir/");
            assertThatThrownBy(() -> noManifestUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));

            // 15. Refused restart outcome is logged safely & pre-swap blocker refuses right before move
            var secondCallBusy = new java.util.concurrent.atomic.AtomicInteger();
            RestartBlocker lateBusy = new RestartBlocker() {
                @Override public String blockerName() { return "late"; }
                @Override public boolean isBusy() { return secondCallBusy.incrementAndGet() >= 2; }
            };
            byte[] validJar = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
            String validSha = StreamDigest.sha256().update(validJar).finishSha256().hex();
            server.createContext("/good/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (validSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
            server.createContext("/good/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, validJar));
            PortalReleaseUpdater lateGated = updater(refresh -> available("3.3.0", "3.4.0"), List.of(lateBusy), SupervisorKind.SYSTEMD, guard, currentJar, base + "/good/");
            assertThatThrownBy(() -> lateGated.triggerUpdate("3.4.0"))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RESTART_BUSY"));

            byte[] jarBeforeRefusal = Files.readAllBytes(currentJar);
            PortalReleaseUpdater refusedRestart = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("op-1")),
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                immediateScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                currentJar,
                URI.create(base + "/good/")
            );
            assertThat(refusedRestart.triggerUpdate("3.4.0").restartScheduled()).isTrue();
            // Delayed restart refusal automatically rolls back the staged JAR, clears marker, and unlocks further updates
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(jarBeforeRefusal);
            assertThat(guard.hasPending()).isFalse();
            assertThat(refusedRestart.triggerUpdate("3.4.0").restartScheduled()).isTrue();

            // Delayed/unfired task keeps updating=true so concurrent triggerUpdate throws 409 UPDATE_IN_PROGRESS
            PortalReleaseUpdater inFlightUpdater = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> new RestartOutcome.Accepted(75, reason),
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                deferredScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                currentJar,
                URI.create(base + "/good/")
            );
            assertThat(inFlightUpdater.triggerUpdate("3.4.0").restartScheduled()).isTrue();
            assertThatThrownBy(() -> inFlightUpdater.triggerUpdate("3.4.0"))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("UPDATE_IN_PROGRESS"));

            // Scheduler failure rolls back staged JAR, clears marker, and unlocks further updates
            Path scheduleFailJar = Files.write(jarDir.resolve("opermand-sched-fail.jar"), origBytes);
            PortalReleaseUpdater schedulerFailUpdater = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> new RestartOutcome.Accepted(75, reason),
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                failingScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                scheduleFailJar,
                URI.create(base + "/good/")
            );
            assertThatThrownBy(() -> schedulerFailUpdater.triggerUpdate("3.4.0"))
                .isInstanceOf(IllegalStateException.class);
            assertThat(Files.readAllBytes(scheduleFailJar)).isEqualTo(origBytes);
            assertThat(guard.hasPending()).isFalse();

            // Backup pruning retains only the 2 newest regular backups and ignores unrelated/invalid inputs
            Path pruneDir = Files.createDirectories(root.resolve("prune-lib"));
            Path unrelated = Files.writeString(pruneDir.resolve("opermand.jar"), "keep");
            Path bakSubdir = Files.createDirectories(pruneDir.resolve("opermand.jar.bak.dir"));
            Path bakManualA = Files.writeString(pruneDir.resolve("opermand.jar.bak.alpha"), "man-a");
            Path bakManualB = Files.writeString(pruneDir.resolve("opermand.jar.bak.beta"), "man-b");
            Path bakOld1 = Files.writeString(pruneDir.resolve("opermand.jar.bak.100"), "old1");
            Path bakOld2 = Files.writeString(pruneDir.resolve("opermand.jar.bak.200"), "old2");
            Path bakNew1 = Files.writeString(pruneDir.resolve("opermand.jar.bak.300"), "new1");
            Path bakNew2 = Files.writeString(pruneDir.resolve("opermand.jar.bak.400"), "new2");
            PortalReleaseUpdater.pruneOldBackups(null, "opermand.jar", 2);
            PortalReleaseUpdater.pruneOldBackups(pruneDir, " ", 2);
            PortalReleaseUpdater.pruneOldBackups(pruneDir, "opermand.jar", 0);
            PortalReleaseUpdater.pruneOldBackups(unrelated, "opermand.jar", 2);
            PortalReleaseUpdater.pruneOldBackups(pruneDir, "opermand.jar", 2);
            assertThat(Files.exists(unrelated)).isTrue();
            assertThat(Files.isDirectory(bakSubdir)).isTrue();
            assertThat(Files.exists(bakManualA)).isFalse();
            assertThat(Files.exists(bakManualB)).isFalse();
            assertThat(Files.exists(bakOld1)).isFalse();
            assertThat(Files.exists(bakOld2)).isFalse();
            assertThat(Files.exists(bakNew1)).isTrue();
            assertThat(Files.exists(bakNew2)).isTrue();

            // Delayed callback throwing RuntimeException triggers rollback, marker cleanup, and lock release
            Path callbackThrowJar = Files.write(jarDir.resolve("opermand-cb-throw.jar"), origBytes);
            PortalReleaseUpdater callbackThrowUpdater = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> {
                    throw new IllegalStateException("restart hook boom");
                },
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                immediateScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                callbackThrowJar,
                URI.create(base + "/good/")
            );
            assertThat(callbackThrowUpdater.triggerUpdate("3.4.0").restartScheduled()).isTrue();
            assertThat(Files.readAllBytes(callbackThrowJar)).isEqualTo(origBytes);
            assertThat(guard.hasPending()).isFalse();
            assertThat(callbackThrowUpdater.triggerUpdate("3.4.0").restartScheduled()).isTrue();

            // 16. CodeSource URI parsing, default host allowlist, and production constructor
            String jarUriStr = currentJar.toUri().toString();
            String rawPath = currentJar.toUri().getRawPath();
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:nested:" + jarUriStr + "!/BOOT-INF/classes!/"))
                .isEqualTo(currentJar.toAbsolutePath().normalize());
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:nested:" + rawPath + "/!BOOT-INF/classes!/"))
                .isEqualTo(currentJar.toAbsolutePath().normalize());
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:" + jarUriStr + "!/BOOT-INF/lib/x.jar"))
                .isEqualTo(currentJar.toAbsolutePath().normalize());
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec(jarUriStr))
                .isEqualTo(currentJar.toAbsolutePath().normalize());
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec(jarDir.toUri().toString())).isNull();
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec("https://github.com/jaeseongs95/Opermand")).isNull();
            assertThat(PortalReleaseUpdater.parseCodeSourceSpec(" ")).isNull();

            PortalReleaseUpdater.validateDownloadUri(URI.create("https://github.com/jaeseongs95/Opermand/releases/download/v3.4.0/SHA256SUMS.txt"), null);
            PortalReleaseUpdater.validateDownloadUri(URI.create("https://objects.githubusercontent.com/artifact/opermand-server.jar"), null);
            assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("http://github.com/jaeseongs95/Opermand"), null))
                .isInstanceOf(AdminApiException.class);
            assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("https://evil.example/payload"), null))
                .isInstanceOf(AdminApiException.class);

            PortalReleaseUpdater prodCtor = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> new RestartOutcome.Accepted(75, reason),
                new RestartGate(List.of()),
                guard,
                new io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry(),
                new org.springframework.mock.env.MockEnvironment(),
                immediateScheduler(),
                FIXED_CLOCK
            );
            assertThat(prodCtor.capability().supported()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static byte[] buildZipWithoutManifest() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(out)) {
            zos.putNextEntry(new java.util.zip.ZipEntry("hello.txt"));
            zos.write("x".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static PortalReleaseUpdater updater(
        ReleaseCheckPort checkPort,
        List<RestartBlocker> blockers,
        SupervisorKind supervisor,
        StartupFailureGuard guard,
        Path targetJar,
        String baseUri
    ) {
        return new PortalReleaseUpdater(
            checkPort,
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(blockers),
            guard,
            supervisor,
            immediateScheduler(),
            FIXED_CLOCK,
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
            targetJar,
            URI.create(baseUri)
        );
    }

    private static ReleaseCheckPort.ReleaseStatusView available(String current, String latest) {
        return new ReleaseCheckPort.ReleaseStatusView(
            current, latest, true, "update_available", ReleaseCheckPort.DEFAULT_RELEASE_URL, "2026-12-02T04:00:00Z", 1L
        );
    }

    @Test
    @DisplayName("handles CodeSource edge cases, custom download URL rules, malformed checksums, wrong Main-Class, semver ties, I/O errors, and backup tie-breaks")
    void coversBoundaryValidationChecksumsAndBackupPruning(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), "old-jar".getBytes(StandardCharsets.UTF_8));
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);

        // targetJarOverride == null under SYSTEMD hits resolveRunningJarPath() -> TARGET_JAR_NOT_RESOLVED in test classpath
        PortalReleaseUpdater noOverride = updater(refresh -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, null, "http://127.0.0.1:8080/dl/");
        assertThat(noOverride.capability().supported()).isFalse();
        assertThat(noOverride.capability().reason()).isEqualTo("TARGET_JAR_NOT_RESOLVED");

        // parseCodeSourceSpec boundary forms (including /! delimiter, non-file scheme, malformed syntax)
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:nested:" + currentJar.toUri().getRawPath() + "/!BOOT-INF"))
            .isEqualTo(currentJar.toAbsolutePath().normalize());
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:nested:https://github.com/opermand.jar!/BOOT-INF")).isNull();
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:https://github.com/opermand.jar!/BOOT-INF")).isNull();
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("://bad uri")).isNull();

        // validateDownloadUri scheme, port, and host mismatches against custom base URI
        URI customBase = URI.create("http://127.0.0.1:8080/dl/");
        PortalReleaseUpdater.validateDownloadUri(URI.create("http://127.0.0.1:8080/dl/a"), customBase);
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("https://127.0.0.1:8080/dl/a"), customBase))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("http://127.0.0.1:9090/dl/a"), customBase))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("http://localhost:8080/dl/a"), customBase))
            .isInstanceOf(AdminApiException.class);

        // parseExpectedSha256 skips malformed lines and parses binary '*' prefix cleanly
        String validHex = "0123456789abcdef".repeat(4);
        String mixedChecksums = "\n# comment\nshort\n"
            + "g".repeat(64) + "  opermand-server.jar\n"
            + "a".repeat(64) + "Xopermand-server.jar\n"
            + "a".repeat(64) + "  \n"
            + "a".repeat(64) + " *\n"
            + "a".repeat(64) + " *   \n"
            + validHex + " *opermand-server.jar\n";
        assertThat(PortalReleaseUpdater.parseExpectedSha256(mixedChecksums, "opermand-server.jar")).hasSize(32);

        // pruneOldBackups defensive guards and non-numeric suffix tie-breaking
        PortalReleaseUpdater.pruneOldBackups(null, "opermand.jar", 2);
        PortalReleaseUpdater.pruneOldBackups(jarDir, null, 2);
        PortalReleaseUpdater.pruneOldBackups(jarDir, " ", 2);
        PortalReleaseUpdater.pruneOldBackups(jarDir, "opermand.jar", 0);
        PortalReleaseUpdater.pruneOldBackups(currentJar, "opermand.jar", 2);
        PortalReleaseUpdater.pruneOldBackups(jarDir.resolve("missing"), "opermand.jar", 2);
        Files.writeString(jarDir.resolve("opermand.jar.bak.abc"), "a");
        Files.writeString(jarDir.resolve("opermand.jar.bak.def"), "b");
        Files.writeString(jarDir.resolve("opermand.jar.bak.100"), "1");
        Files.writeString(jarDir.resolve("opermand.jar.bak.200"), "2");
        PortalReleaseUpdater.pruneOldBackups(jarDir, "opermand.jar", 2);
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.200"))).isTrue();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.100"))).isTrue();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.abc"))).isFalse();
        assertThat(Files.exists(jarDir.resolve("opermand.jar.bak.def"))).isFalse();

        // Semver equality / null latestVersion / uppercase 'V' tag
        PortalReleaseUpdater equalVer = updater(refresh -> available("3.4.0", "v3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/");
        assertThatThrownBy(() -> equalVer.triggerUpdate(null)).isInstanceOf(AdminApiException.class)
            .extracting("code").isEqualTo("NO_UPDATE_AVAILABLE");
        PortalReleaseUpdater nullVer = updater(refresh -> available("3.4.0", null), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/");
        assertThatThrownBy(() -> nullVer.triggerUpdate(null)).isInstanceOf(AdminApiException.class)
            .extracting("code").isEqualTo("NO_UPDATE_AVAILABLE");

        // Wrong Main-Class rejected as RELEASE_JAR_INVALID + uppercase V expectedTag
        byte[] wrongMainJar = buildSyntheticBootJar("com.example.NotJarLauncher", "io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String wrongMainSha = StreamDigest.sha256().update(wrongMainJar).finishSha256().hex();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dl/v3.5.0/SHA256SUMS.txt", ex -> respond(ex, 200, (wrongMainSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/dl/v3.5.0/opermand-server.jar", ex -> respond(ex, 200, wrongMainJar));
        server.start();
        try {
            PortalReleaseUpdater badMainUpdater = updater(
                refresh -> available("3.4.0", "V3.5.0"),
                List.of(),
                SupervisorKind.SYSTEMD,
                guard,
                currentJar,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/dl/"
            );
            assertThatThrownBy(() -> badMainUpdater.triggerUpdate("V3.5.0"))
                .isInstanceOf(AdminApiException.class)
                .extracting("code").isEqualTo("RELEASE_JAR_INVALID");
        } finally {
            server.stop(0);
        }

        // Closed TCP port triggers IOException -> BAD_GATEWAY / RELEASE_DOWNLOAD_FAILED
        int closedPort;
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        PortalReleaseUpdater ioErrUpdater = updater(
            refresh -> available("3.4.0", "3.5.0"),
            List.of(),
            SupervisorKind.SYSTEMD,
            guard,
            currentJar,
            "http://127.0.0.1:" + closedPort + "/dl/"
        );
        assertThatThrownBy(() -> ioErrUpdater.triggerUpdate(null))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(apiEx.code()).isEqualTo("RELEASE_DOWNLOAD_FAILED");
            });

        // Delayed restart refusal when backup JAR has been removed clears pending marker without throwing
        byte[] validJarBytes = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String validJarSha = StreamDigest.sha256().update(validJarBytes).finishSha256().hex();
        HttpServer refusedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        refusedServer.createContext("/dl/v3.5.1/SHA256SUMS.txt", ex -> respond(ex, 200, (validJarSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        refusedServer.createContext("/dl/v3.5.1/opermand-server.jar", ex -> respond(ex, 200, validJarBytes));
        refusedServer.start();
        try {
            AtomicReference<Runnable> scheduledTask = new AtomicReference<>();
            TaskScheduler capturingScheduler = new TaskScheduler() {
                @Override
                public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
                    scheduledTask.set(task);
                    return null;
                }

                @Override
                public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
                    scheduledTask.set(task);
                    return null;
                }

                @Override
                public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, java.time.Duration period) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, java.time.Duration period) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, java.time.Duration delay) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, java.time.Duration delay) {
                    throw new UnsupportedOperationException();
                }
            };
            PortalReleaseUpdater missingBackupRollbackUpdater = new PortalReleaseUpdater(
                refresh -> available("3.4.0", "3.5.1"),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("live-session")),
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                capturingScheduler,
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                currentJar,
                URI.create("http://127.0.0.1:" + refusedServer.getAddress().getPort() + "/dl/")
            );
            assertThat(missingBackupRollbackUpdater.triggerUpdate("v3.5.1").restartScheduled()).isTrue();
            Path backupPath = jarDir.resolve("opermand.jar.bak." + FIXED_CLOCK.instant().getEpochSecond());
            Files.deleteIfExists(backupPath);
            scheduledTask.get().run();
            assertThat(guard.hasPending()).isTrue();
        } finally {
            refusedServer.stop(0);
        }
    }

    @Test
    @DisplayName("protects current backup during clock regression, preserves marker if rollback fails, and rejects pinned-host ports/userInfo")
    void protectsBackupOnClockRegressionPreservesMarkerOnRollbackFailureAndRejectsUnsafeUri(@TempDir Path root) throws Exception {
        // 1. Pinned host URI rejects non-443 ports and userInfo
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(
            URI.create("https://github.com:8443/jaeseongs95/Opermand/releases/download/v4.3.5/opermand-server.jar"), null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(
            URI.create("https://user@github.com/jaeseongs95/Opermand/releases/download/v4.3.5/opermand-server.jar"), null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());

        // 2. Clock regression does not prune the newly created backupJar
        Path libDir = Files.createDirectories(root.resolve("lib-clock"));
        Files.writeString(libDir.resolve("opermand.jar.bak.5000"), "old1", StandardCharsets.UTF_8);
        Files.writeString(libDir.resolve("opermand.jar.bak.4000"), "old2", StandardCharsets.UTF_8);
        Path newBackup = Files.writeString(libDir.resolve("opermand.jar.bak.1000"), "current", StandardCharsets.UTF_8);
        PortalReleaseUpdater.pruneOldBackups(libDir, "opermand.jar", 2, newBackup);
        assertThat(Files.exists(newBackup)).isTrue();
        assertThat(Files.exists(libDir.resolve("opermand.jar.bak.5000"))).isTrue();
        assertThat(Files.exists(libDir.resolve("opermand.jar.bak.4000"))).isFalse();

        // 3. Rollback failure preserves pending marker so next boot can recover
        Path jarDir = Files.createDirectories(root.resolve("lib-rb"));
        Path dataDir = Files.createDirectories(root.resolve("data-rb"));
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), "old-jar-bytes".getBytes(StandardCharsets.UTF_8));
        byte[] newJarBytes = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String newSha = StreamDigest.sha256().update(newJarBytes).finishSha256().hex();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/download/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (newSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/download/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, newJarBytes));
        server.start();
        try {
            StartupFailureGuard guard = new StartupFailureGuard(dataDir);
            PortalReleaseUpdater updater = new PortalReleaseUpdater(
                refresh -> available("3.3.0", "3.4.0"),
                reason -> {
                    try {
                        Files.deleteIfExists(jarDir.resolve("opermand.jar.bak." + FIXED_CLOCK.instant().getEpochSecond()));
                    } catch (IOException ignored) {
                    }
                    return new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("maintenance"));
                },
                new RestartGate(List.of()),
                guard,
                SupervisorKind.SYSTEMD,
                immediateScheduler(),
                FIXED_CLOCK,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                currentJar,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/download/")
            );
            updater.triggerUpdate("v3.4.0");
            assertThat(guard.hasPending()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    private static byte[] buildSyntheticBootJar(String startClass) throws IOException {
        return buildSyntheticBootJar("org.springframework.boot.loader.launch.JarLauncher", startClass);
    }

    private static byte[] buildSyntheticBootJar(String mainClass, String startClass) throws IOException {
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.put(Attributes.Name.MAIN_CLASS, mainClass);
        attrs.putValue("Start-Class", startClass);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(out, manifest)) {
            jos.putNextEntry(new JarEntry("BOOT-INF/classes/placeholder.txt"));
            jos.write("ok".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return out.toByteArray();
    }

    private static void respond(HttpExchange ex, int status, byte[] body) throws IOException {
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static TaskScheduler immediateScheduler() {
        return schedulerFor(true, false);
    }

    private static TaskScheduler deferredScheduler() {
        return schedulerFor(false, false);
    }

    private static TaskScheduler failingScheduler() {
        return schedulerFor(false, true);
    }

    private static TaskScheduler schedulerFor(boolean runInline, boolean failOnSchedule) {
        return new TaskScheduler() {
            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
                if (failOnSchedule) {
                    throw new IllegalStateException("scheduler unavailable");
                }
                if (runInline) {
                    task.run();
                }
                return null;
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
                if (failOnSchedule) {
                    throw new IllegalStateException("scheduler unavailable");
                }
                if (runInline) {
                    task.run();
                }
                return null;
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, java.time.Duration period) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, java.time.Duration period) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, java.time.Duration delay) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, java.time.Duration delay) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
