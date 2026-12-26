package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckStatus;
import io.github.jaeseongs95.opermand.web.admin.ReleaseUpdatePort.SelfUpdateResult;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class PortalReleaseUpdaterTest {

    private static final Logger LOG = LoggerFactory.getLogger(PortalReleaseUpdaterTest.class);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T05:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4293")
    @Test
    @DisplayName("downloads pinned Boot JAR, verifies SHA-256 and manifest, writes rollback marker, swaps JAR, and schedules exit-75 restart")
    void stagesVerifiesAndSchedulesRestartOnValidRelease(@TempDir Path root) throws IOException {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path currentJar = Files.writeString(jarDir.resolve("opermand.jar"), "old-jar-bytes", StandardCharsets.UTF_8);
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
                _ -> available("3.3.0", "3.4.0"),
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4294")
    @Test
    @DisplayName("rejects checksum mismatch, corrupt/non-Boot JAR, untrusted redirects, downgrades, busy gates, and unsupervised runs")
    void enforcesAllSecurityAndOperationalGuards(@TempDir Path root) throws IOException {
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
            try (PortalReleaseUpdater badSha = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/")) {
                assertThatThrownBy(() -> badSha.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_CHECKSUM_MISMATCH"));
            }
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(origBytes);
            assertThat(guard.hasPending()).isFalse();

            // 2. Invalid Boot manifest Start-Class
            try (PortalReleaseUpdater badManifest = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-jar/")) {
                assertThatThrownBy(() -> badManifest.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));
            }
            assertThat(Files.readAllBytes(currentJar)).isEqualTo(origBytes);

            // 3. Untrusted redirect host rejected
            try (PortalReleaseUpdater ssrf = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/ssrf/")) {
                assertThatThrownBy(() -> ssrf.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_HOST_REJECTED"));
            }

            // 4. Downgrade/no-update rejected
            try (PortalReleaseUpdater downgrade = updater(
                _ -> new ReleaseCheckPort.ReleaseStatusView("3.3.0", "3.2.0", false, ReleaseCheckStatus.UP_TO_DATE, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, 1L),
                List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/"
            )) {
                assertThatThrownBy(() -> downgrade.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).status()).isEqualTo(HttpStatus.CONFLICT));
            }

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
            try (PortalReleaseUpdater gated = updater(_ -> available("3.3.0", "3.4.0"), List.of(busy), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/")) {
                assertThatThrownBy(() -> gated.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RESTART_BUSY"));
            }

            // 6. Unsupervised runtime without target override reports NO_SUPERVISOR
            try (PortalReleaseUpdater unsupervised = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.NONE, guard, null, base + "/bad-sha/")) {
                assertThat(unsupervised.capability().supported()).isFalse();
                assertThat(unsupervised.capability().reason()).isEqualTo("NO_SUPERVISOR");
                assertThatThrownBy(() -> unsupervised.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("NO_SUPERVISOR"));
            }

            // 7. Windows service & invalid/non-jar targets
            try (PortalReleaseUpdater winSvc = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.WINDOWS_SERVICE, guard, null, base + "/bad-sha/")) {
                assertThat(winSvc.capability().reason()).isEqualTo("WINDOWS_SERVICE_MANUAL_UPDATE");
            }

            Path txtFile = Files.writeString(jarDir.resolve("not-a-jar.txt"), "x", StandardCharsets.UTF_8);
            try (PortalReleaseUpdater nonJar = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, txtFile, base + "/bad-sha/")) {
                assertThat(nonJar.capability().reason()).isEqualTo("TARGET_JAR_NOT_RESOLVED");
            }

            // 8. expectedTag mismatch -> RELEASE_VERSION_CHANGED
            try (PortalReleaseUpdater tagMismatch = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/bad-sha/")) {
                assertThatThrownBy(() -> tagMismatch.triggerUpdate("v3.5.0"))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_VERSION_CHANGED"));
            }

            // 9. Missing upstream checksums (404) -> RELEASE_DOWNLOAD_FAILED
            try (PortalReleaseUpdater missingAsset = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/missing/")) {
                assertThatThrownBy(() -> missingAsset.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));
            }

            // 10. Non-zip JAR bytes with matching SHA-256 -> RELEASE_JAR_INVALID
            byte[] corruptJar = "not-a-zip-archive".getBytes(StandardCharsets.UTF_8);
            String corruptSha = StreamDigest.sha256().update(corruptJar).finishSha256().hex();
            server.createContext("/corrupt/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (corruptSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
            server.createContext("/corrupt/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, corruptJar));
            try (PortalReleaseUpdater corrupt = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/corrupt/")) {
                assertThatThrownBy(() -> corrupt.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));
            }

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
            try (PortalReleaseUpdater loopUpdater = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/loop/")) {
                assertThatThrownBy(() -> loopUpdater.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));
            }

            server.createContext("/noloc/v3.4.0/SHA256SUMS.txt", ex -> {
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            try (PortalReleaseUpdater noLocUpdater = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/noloc/")) {
                assertThatThrownBy(() -> noLocUpdater.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_DOWNLOAD_FAILED"));
            }

            // 13. Oversize checksums payload (> 64 KiB) -> RELEASE_ASSET_TOO_LARGE
            byte[] hugeChecksums = "a".repeat(70 * 1024).getBytes(StandardCharsets.UTF_8);
            server.createContext("/huge-sum/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, hugeChecksums));
            try (PortalReleaseUpdater hugeSumUpdater = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/huge-sum/")) {
                assertThatThrownBy(() -> hugeSumUpdater.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_ASSET_TOO_LARGE"));
            }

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
            try (PortalReleaseUpdater noManifestUpdater = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, base + "/redir/")) {
                assertThatThrownBy(() -> noManifestUpdater.triggerUpdate(null))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RELEASE_JAR_INVALID"));
            }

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
            try (PortalReleaseUpdater lateGated = updater(_ -> available("3.3.0", "3.4.0"), List.of(lateBusy), SupervisorKind.SYSTEMD, guard, currentJar, base + "/good/")) {
                assertThatThrownBy(() -> lateGated.triggerUpdate("3.4.0"))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> assertThat(((AdminApiException) ex).code()).isEqualTo("RESTART_BUSY"));
            }

            byte[] jarBeforeRefusal = Files.readAllBytes(currentJar);
            PortalReleaseUpdater refusedRestart = new PortalReleaseUpdater(
                _ -> available("3.3.0", "3.4.0"),
                _ -> new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("op-1")),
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
                _ -> available("3.3.0", "3.4.0"),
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
                _ -> available("3.3.0", "3.4.0"),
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
                _ -> available("3.3.0", "3.4.0"),
                _ -> {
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

            try (PortalReleaseUpdater prodCtor = new PortalReleaseUpdater(
                _ -> available("3.3.0", "3.4.0"),
                reason -> new RestartOutcome.Accepted(75, reason),
                new RestartGate(List.of()),
                guard,
                new io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry(),
                new org.springframework.mock.env.MockEnvironment(),
                immediateScheduler(),
                FIXED_CLOCK
            )) {
                assertThat(prodCtor.capability().supported()).isFalse();
            }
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
            current, latest, true, ReleaseCheckStatus.UPDATE_AVAILABLE, ReleaseCheckPort.DEFAULT_RELEASE_URL, "2026-12-02T04:00:00Z", 1L
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4295")
    @Test
    @DisplayName("handles CodeSource edge cases, custom download URL rules, malformed checksums, wrong Main-Class, semver ties, I/O errors, and backup tie-breaks")
    void coversBoundaryValidationChecksumsAndBackupPruning(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path currentJar = Files.writeString(jarDir.resolve("opermand.jar"), "old-jar", StandardCharsets.UTF_8);
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);

        // targetJarOverride == null under SYSTEMD hits resolveRunningJarPath() -> TARGET_JAR_NOT_RESOLVED in test classpath
        try (PortalReleaseUpdater noOverride = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, null, "http://127.0.0.1:8080/dl/")) {
            assertThat(noOverride.capability().supported()).isFalse();
            assertThat(noOverride.capability().reason()).isEqualTo("TARGET_JAR_NOT_RESOLVED");
        }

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
        try (PortalReleaseUpdater equalVer = updater(_ -> available("3.4.0", "v3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/")) {
            assertThatThrownBy(() -> equalVer.triggerUpdate(null)).isInstanceOf(AdminApiException.class)
                .extracting("code").isEqualTo("NO_UPDATE_AVAILABLE");
        }
        try (PortalReleaseUpdater nullVer = updater(_ -> available("3.4.0", null), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/")) {
            assertThatThrownBy(() -> nullVer.triggerUpdate(null)).isInstanceOf(AdminApiException.class)
                .extracting("code").isEqualTo("NO_UPDATE_AVAILABLE");
        }

        // Wrong Main-Class rejected as RELEASE_JAR_INVALID + uppercase V expectedTag
        byte[] wrongMainJar = buildSyntheticBootJar("com.example.NotJarLauncher", "io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String wrongMainSha = StreamDigest.sha256().update(wrongMainJar).finishSha256().hex();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dl/v3.5.0/SHA256SUMS.txt", ex -> respond(ex, 200, (wrongMainSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/dl/v3.5.0/opermand-server.jar", ex -> respond(ex, 200, wrongMainJar));
        server.start();
        try (PortalReleaseUpdater badMainUpdater = updater(
            _ -> available("3.4.0", "V3.5.0"),
            List.of(),
            SupervisorKind.SYSTEMD,
            guard,
            currentJar,
            "http://127.0.0.1:" + server.getAddress().getPort() + "/dl/"
        )) {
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
        try (PortalReleaseUpdater ioErrUpdater = updater(
            _ -> available("3.4.0", "3.5.0"),
            List.of(),
            SupervisorKind.SYSTEMD,
            guard,
            currentJar,
            "http://127.0.0.1:" + closedPort + "/dl/"
        )) {
            assertThatThrownBy(() -> ioErrUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> {
                    AdminApiException apiEx = (AdminApiException) ex;
                    assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(apiEx.code()).isEqualTo("RELEASE_DOWNLOAD_FAILED");
                });
        }

        // Delayed restart refusal when backup JAR has been removed preserves pending marker without throwing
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
                public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) {
                    scheduledTask.set(task);
                    return null;
                }

                @Override
                public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                    scheduledTask.set(task);
                    return NO_OP_FUTURE;
                }

                @Override
                public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) {
                    throw new UnsupportedOperationException();
                }
            };
            PortalReleaseUpdater missingBackupRollbackUpdater = new PortalReleaseUpdater(
                _ -> available("3.4.0", "3.5.1"),
                _ -> new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("live-session")),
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4296")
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
        Path currentJar = Files.writeString(jarDir.resolve("opermand.jar"), "old-jar-bytes", StandardCharsets.UTF_8);
        byte[] newJarBytes = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String newSha = StreamDigest.sha256().update(newJarBytes).finishSha256().hex();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/download/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, (newSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/download/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, newJarBytes));
        server.start();
        try {
            StartupFailureGuard guard = new StartupFailureGuard(dataDir);
            PortalReleaseUpdater updater = new PortalReleaseUpdater(
                _ -> available("3.3.0", "3.4.0"),
                _ -> {
                    try {
                        Files.deleteIfExists(jarDir.resolve("opermand.jar.bak." + FIXED_CLOCK.instant().getEpochSecond()));
                    } catch (IOException ex) {
                        LOG.debug("Failed to delete backup JAR while simulating rollback failure", ex);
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4297")
    @Test
    @DisplayName("handles capability overrides, invalid versions/tags, URI/checksum edge cases, redirects, interruption, close lifecycle, and aborted swap cleanup")
    void coversCapabilityOverridesRedirectsInterruptionAndSwapFailureCleanup(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib-extra"));
        Path dataDir = Files.createDirectories(root.resolve("data-extra"));
        byte[] oldJar = "old-jar-payload".getBytes(StandardCharsets.UTF_8);
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), oldJar);
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);

        // 1. close() closes owned HttpClient (production ctor) and does not close injected HttpClient
        AtomicBoolean injectedClosed = new AtomicBoolean(false);
        StubHttpClient injectedClient = new StubHttpClient((_, _) -> StubResponse.of(500, Map.of(), null), injectedClosed);
        PortalReleaseUpdater customClientUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.WINDOWS_SERVICE,
            immediateScheduler(),
            FIXED_CLOCK,
            injectedClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/no-trailing-slash")
        );
        // WINDOWS_SERVICE and NONE with explicit targetJarOverride report READY
        assertThat(customClientUpdater.capability().supported()).isTrue();
        assertThat(customClientUpdater.capability().reason()).isEqualTo(SelfUpdateReason.READY.code());
        customClientUpdater.close();
        assertThat(injectedClosed.get()).isFalse();

        PortalReleaseUpdater noneWithOverride = updater(
            _ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.NONE, guard, currentJar, "http://127.0.0.1:8080/dl"
        );
        assertThat(noneWithOverride.capability().supported()).isTrue();

        PortalReleaseUpdater ownedClientUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            new io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry(),
            new org.springframework.mock.env.MockEnvironment(),
            immediateScheduler(),
            FIXED_CLOCK
        );
        ownedClientUpdater.close();
        assertThat(ownedClientUpdater.capability().supported()).isFalse();

        // 2. Root path (parent == null) and missing/directory targetJar return TARGET_JAR_NOT_RESOLVED
        Path fsRoot = root.getRoot();
        PortalReleaseUpdater rootTarget = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, fsRoot, "http://127.0.0.1:8080/dl/");
        assertThat(rootTarget.capability().supported()).isFalse();
        assertThat(rootTarget.capability().reason()).isEqualTo(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());

        PortalReleaseUpdater missingJar = updater(
            _ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, jarDir.resolve("absent.jar"), "http://127.0.0.1:8080/dl/"
        );
        assertThat(missingJar.capability().supported()).isFalse();
        assertThat(missingJar.capability().reason()).isEqualTo(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());

        Path dirAsJar = Files.createDirectories(jarDir.resolve("dir-as.jar"));
        PortalReleaseUpdater dirJar = updater(
            _ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, dirAsJar, "http://127.0.0.1:8080/dl/"
        );
        assertThat(dirJar.capability().supported()).isFalse();
        assertThat(dirJar.capability().reason()).isEqualTo(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());

        // 3. Invalid currentVersion -> NO_UPDATE_AVAILABLE; non-semver expectedTag -> RELEASE_VERSION_CHANGED
        PortalReleaseUpdater badCurrent = updater(_ -> available("not-semver", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/");
        assertThatThrownBy(() -> badCurrent.triggerUpdate(null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.NO_UPDATE_AVAILABLE.code());

        PortalReleaseUpdater badExpectedTag = updater(_ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, currentJar, "http://127.0.0.1:8080/dl/");
        assertThatThrownBy(() -> badExpectedTag.triggerUpdate("not-a-semver"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_VERSION_CHANGED.code());

        // 4. parseCodeSourceSpec boundary inputs (null, delimiterless jar/nested URIs, root file URI)
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec(null)).isNull();
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:nested:" + currentJar.toUri()))
            .isEqualTo(currentJar.toAbsolutePath().normalize());
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("jar:" + currentJar.toUri()))
            .isEqualTo(currentJar.toAbsolutePath().normalize());
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec(fsRoot.toUri().toString())).isNull();

        // 5. validateDownloadUri null scheme/host and pinned host with explicit :443
        PortalReleaseUpdater.validateDownloadUri(URI.create("https://release-assets.githubusercontent.com:443/asset/opermand-server.jar"), null);
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("/relative/path"), null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("https:///no-host"), null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("http://127.0.0.1:8080/a"), URI.create("/no-scheme")))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        assertThatThrownBy(() -> PortalReleaseUpdater.validateDownloadUri(URI.create("http://127.0.0.1:8080/a"), URI.create("http:///no-host")))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_HOST_REJECTED.code());

        // 6. parseExpectedSha256 null text and uppercase/boundary hex characters
        assertThatThrownBy(() -> PortalReleaseUpdater.parseExpectedSha256(null, "opermand-server.jar"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo("RELEASE_CHECKSUMS_INVALID");
        String boundaryLines = "/".repeat(64) + "  opermand-server.jar\n"
            + ":".repeat(64) + "  opermand-server.jar\n"
            + "@".repeat(64) + "  opermand-server.jar\n"
            + "G".repeat(64) + "  opermand-server.jar\n"
            + "`".repeat(64) + "  opermand-server.jar\n"
            + "0123456789ABCDEF".repeat(4) + "  opermand-server.jar\n";
        assertThat(PortalReleaseUpdater.parseExpectedSha256(boundaryLines, "opermand-server.jar")).hasSize(32);

        // 7. StubHttpClient: InterruptedException restores interrupt flag; 1xx null-body & blank-Location rejected;
        //    301/303/307/308 redirects & default GitHub download base URI validated
        try (PortalReleaseUpdater interruptedUpdater = newInterruptedUpdater(guard, currentJar)) {
            assertThatThrownBy(() -> interruptedUpdater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .extracting(ex -> ((AdminApiException) ex).code())
                .isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            if (Thread.interrupted()) {
                LOG.debug("Cleared leftover interrupt flag after download interruption test");
            }
        }

        StubHttpClient infoStatusNullBodyClient = new StubHttpClient((_, _) -> StubResponse.of(199, Map.of(), null), new AtomicBoolean());
        PortalReleaseUpdater infoStatusUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            infoStatusNullBodyClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl")
        );
        assertThatThrownBy(() -> infoStatusUpdater.triggerUpdate(null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());

        StubHttpClient badUtf8ChecksumsClient = new StubHttpClient(
            (_, _) -> StubResponse.of(200, Map.of(), new byte[] {(byte) 0xC3, 0x28, 0x0A}),
            new AtomicBoolean()
        );
        try (PortalReleaseUpdater badUtf8Updater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            badUtf8ChecksumsClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl")
        )) {
            assertThatThrownBy(() -> badUtf8Updater.triggerUpdate(null))
                .isInstanceOf(AdminApiException.class)
                .extracting(ex -> ((AdminApiException) ex).code())
                .isEqualTo("RELEASE_CHECKSUMS_INVALID");
        }

        StubHttpClient blankLocClient = new StubHttpClient(
            (_, _) -> StubResponse.of(307, Map.of("Location", List.of("   ")), new byte[0]),
            new AtomicBoolean()
        );
        PortalReleaseUpdater blankLocUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            blankLocClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl/")
        );
        assertThatThrownBy(() -> blankLocUpdater.triggerUpdate(null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());

        // Chain 301 -> 303 -> 308 across pinned GitHub hosts with default base URI (downloadBaseUriOverride == null)
        byte[] validJar = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String validSha = StreamDigest.sha256().update(validJar).finishSha256().hex();
        byte[] checksumBytes = (validSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8);
        Path redirectTargetJar = Files.write(jarDir.resolve("opermand-redir.jar"), oldJar);
        SelfUpdateResult chainResult = runPinnedHostRedirectChain(validJar, checksumBytes, guard, redirectTargetJar);
        assertThat(chainResult.restartScheduled()).isTrue();
        assertThat(Files.readAllBytes(redirectTargetJar)).isEqualTo(validJar);
        guard.clearPendingOnHealthyStartup();

        // 8. Aborted JAR swap after writePending deletes the pending marker and releases the update lock
        Path swapFailJar = Files.write(jarDir.resolve("opermand-swap-fail.jar"), oldJar);
        StartupFailureGuard swapFailGuard = new StartupFailureGuard(root.resolve("data-swap-fail")) {
            @Override
            public void writePending(Path targetFile, Path backupFile) {
                super.writePending(targetFile, backupFile);
                try {
                    Files.delete(targetFile);
                    Files.createDirectories(targetFile.resolve("non-empty-blocker"));
                } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            }
        };
        StubHttpClient directJarClient = new StubHttpClient((req, _) ->
            req.uri().getPath().endsWith("/SHA256SUMS.txt")
                ? StubResponse.of(200, Map.of(), checksumBytes)
                : StubResponse.of(200, Map.of(), validJar),
            new AtomicBoolean()
        );
        PortalReleaseUpdater swapFailUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            swapFailGuard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            directJarClient,
            swapFailJar,
            URI.create("http://127.0.0.1:8080/dl")
        );
        assertThatThrownBy(() -> swapFailUpdater.triggerUpdate("v3.4.0"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
            });
        assertThat(swapFailGuard.hasPending()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4298")
    @Test
    @DisplayName("rejects read-only target JARs and symlink or NTFS junction backup directories fail-closed")
    void rejectsReadOnlyTargetJarAndSymlinkOrJunctionBackupDirectory(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("ro-lib"));
        Path dataDir = Files.createDirectories(root.resolve("ro-data"));
        Path roJar = Files.writeString(jarDir.resolve("opermand.jar"), "old-jar", StandardCharsets.UTF_8);
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);

        // 1. A target JAR without write permission reports TARGET_JAR_NOT_WRITABLE
        boolean madeReadOnly = roJar.toFile().setWritable(false);
        try {
            assertThat(madeReadOnly).isTrue();
            assertThat(Files.isWritable(roJar))
                .as("target JAR must be non-writable after setWritable(false)")
                .isFalse();
            try (PortalReleaseUpdater roUpdater = updater(
                _ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, roJar, "http://127.0.0.1:8080/dl/"
            )) {
                assertThat(roUpdater.capability().supported()).isFalse();
                assertThat(roUpdater.capability().reason()).isEqualTo(SelfUpdateReason.TARGET_JAR_NOT_WRITABLE.code());
            }
        } finally {
            if (!roJar.toFile().setWritable(true)) {
                LOG.warn("Could not restore write permission on temporary test JAR '{}'", roJar);
            }
        }

        // 1b. UNC file URI is rejected by parseCodeSourceSpec before filesystem resolution
        assertThat(PortalReleaseUpdater.parseCodeSourceSpec("file://remote-host/share/opermand.jar")).isNull();

        // 2. Symlink (POSIX) or NTFS junction (Windows) directory is rejected by both capability() and pruneOldBackups()
        Path realDir = Files.createDirectories(root.resolve("real-backups"));
        Path realJar = Files.writeString(realDir.resolve("opermand.jar"), "live", StandardCharsets.UTF_8);
        Path bak1 = Files.writeString(realDir.resolve("opermand.jar.bak.100"), "b1", StandardCharsets.UTF_8);
        Path bak2 = Files.writeString(realDir.resolve("opermand.jar.bak.200"), "b2", StandardCharsets.UTF_8);
        Path bak3 = Files.writeString(realDir.resolve("opermand.jar.bak.300"), "b3", StandardCharsets.UTF_8);
        Path linkDir = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(root.resolve("link-backups"), realDir);
        try (PortalReleaseUpdater linkedUpdater = updater(
            _ -> available("3.3.0", "3.4.0"), List.of(), SupervisorKind.SYSTEMD, guard, linkDir.resolve("opermand.jar"), "http://127.0.0.1:8080/dl/"
        )) {
            assertThat(linkedUpdater.capability().supported()).isFalse();
            assertThat(linkedUpdater.capability().reason()).isEqualTo(SelfUpdateReason.SYMLINK_NOT_ALLOWED.code());

            PortalReleaseUpdater.pruneOldBackups(linkDir, "opermand.jar", 1);
            assertThat(Files.exists(realJar)).isTrue();
            assertThat(Files.exists(bak1)).isTrue();
            assertThat(Files.exists(bak2)).isTrue();
            assertThat(Files.exists(bak3)).isTrue();
        } finally {
            Files.deleteIfExists(linkDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4299")
    @Test
    @DisplayName("preserves root cause on AdminApiException failures and attaches suppressed exceptions on aborted cleanup and fsync fallback")
    void preservesExceptionCauseAndSuppressedFailuresAcrossUpdateAndFsync(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("cause-lib"));
        Path dataDir = Files.createDirectories(root.resolve("cause-data"));
        byte[] oldJar = "old-jar-payload".getBytes(StandardCharsets.UTF_8);
        Path currentJar = Files.write(jarDir.resolve("opermand.jar"), oldJar);
        StartupFailureGuard guard = new StartupFailureGuard(dataDir);

        // 1. Download IOException is preserved as AdminApiException cause
        IOException transportFailure = new IOException("simulated transport reset");
        StubHttpClient failingIoClient = new StubHttpClient((_, _) -> {
            throw transportFailure;
        }, new AtomicBoolean());
        PortalReleaseUpdater ioFailureUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            failingIoClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl/")
        );
        assertThatThrownBy(() -> ioFailureUpdater.triggerUpdate("v3.4.0"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                assertThat(apiEx.getCause()).isSameAs(transportFailure);
            });

        // 2. InterruptedException during HTTP send is preserved as AdminApiException cause and restores interrupt flag
        InterruptedException interrupted = new InterruptedException("simulated send interrupt");
        StubHttpClient interruptedClient = new StubHttpClient((_, _) -> {
            throw interrupted;
        }, new AtomicBoolean());
        PortalReleaseUpdater interruptedUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            interruptedClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl/")
        );
        try {
            assertThatThrownBy(() -> interruptedUpdater.triggerUpdate("v3.4.0"))
                .isInstanceOf(AdminApiException.class)
                .satisfies(ex -> {
                    AdminApiException apiEx = (AdminApiException) ex;
                    assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                    assertThat(apiEx.getCause()).isSameAs(interrupted);
                });
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            if (Thread.interrupted()) {
                LOG.debug("Cleared leftover interrupt flag after cause preservation test");
            }
        }

        // 3. Corrupt JAR ZipFile IOException is preserved as AdminApiException cause
        byte[] corruptJar = "not-a-valid-zip-stream".getBytes(StandardCharsets.UTF_8);
        String corruptSha = StreamDigest.sha256().update(corruptJar).finishSha256().hex();
        byte[] corruptChecksums = (corruptSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8);
        StubHttpClient corruptJarClient = new StubHttpClient((req, _) ->
            req.uri().getPath().endsWith("/SHA256SUMS.txt")
                ? StubResponse.of(200, Map.of(), corruptChecksums)
                : StubResponse.of(200, Map.of(), corruptJar),
            new AtomicBoolean()
        );
        PortalReleaseUpdater corruptJarUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            corruptJarClient,
            currentJar,
            URI.create("http://127.0.0.1:8080/dl/")
        );
        assertThatThrownBy(() -> corruptJarUpdater.triggerUpdate("v3.4.0"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_JAR_INVALID.code());
                assertThat(apiEx.getCause()).isInstanceOf(IOException.class);
            });

        // 4. Aborted swap + failed marker cleanup attaches cleanup IOException as suppressed on the primary move IOException
        byte[] validJar = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String validSha = StreamDigest.sha256().update(validJar).finishSha256().hex();
        byte[] validChecksums = (validSha + "  opermand-server.jar\n").getBytes(StandardCharsets.UTF_8);
        StubHttpClient validJarClient = new StubHttpClient((req, _) ->
            req.uri().getPath().endsWith("/SHA256SUMS.txt")
                ? StubResponse.of(200, Map.of(), validChecksums)
                : StubResponse.of(200, Map.of(), validJar),
            new AtomicBoolean()
        );
        Path swapAndCleanupFailJar = Files.write(jarDir.resolve("opermand-suppressed.jar"), oldJar);
        StartupFailureGuard swapAndCleanupFailGuard = new StartupFailureGuard(root.resolve("data-suppressed")) {
            @Override
            public void writePending(Path targetFile, Path backupFile) {
                super.writePending(targetFile, backupFile);
                try {
                    Files.delete(targetFile);
                    Files.createDirectories(targetFile.resolve("non-empty-target"));
                    Files.delete(markerPath());
                    Files.createDirectories(markerPath().resolve("non-empty-marker"));
                } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            }
        };
        PortalReleaseUpdater suppressedUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            swapAndCleanupFailGuard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            validJarClient,
            swapAndCleanupFailJar,
            URI.create("http://127.0.0.1:8080/dl/")
        );
        assertThatThrownBy(() -> suppressedUpdater.triggerUpdate("v3.4.0"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                assertThat(apiEx.getCause()).isInstanceOf(IOException.class);
                assertThat(apiEx.getCause().getSuppressed())
                    .hasSize(1)
                    .allSatisfy(suppressed -> assertThat(suppressed).isInstanceOf(IOException.class));
            });

        // 5. fsyncFile fallback failure preserves primary read IOException as suppressed
        Path missingPath = root.resolve("missing-for-fsync.jar");
        assertThatThrownBy(() -> PortalReleaseUpdater.fsyncFile(missingPath))
            .isInstanceOf(IOException.class)
            .satisfies(ex -> assertThat(ex.getSuppressed())
                .hasSize(1)
                .allSatisfy(suppressed -> assertThat(suppressed).isInstanceOf(IOException.class)));

        // 6. pruneOldBackups sorts non-numeric suffixes last (pruned first) and refuses symlink/NTFS junction jarDir
        Path pruneDir = Files.createDirectories(root.resolve("prune-boundaries"));
        Path newer = Files.writeString(pruneDir.resolve("opermand-server.jar.bak.2000"), "new");
        Path older = Files.writeString(pruneDir.resolve("opermand-server.jar.bak.1000"), "old");
        Path nonNumeric = Files.writeString(pruneDir.resolve("opermand-server.jar.bak.manual"), "manual");
        PortalReleaseUpdater.pruneOldBackups(pruneDir, "opermand-server.jar", 1);
        assertThat(Files.exists(newer)).isTrue();
        assertThat(Files.exists(older)).isFalse();
        assertThat(Files.exists(nonNumeric)).isFalse();

        Path externalBackupDir = Files.createDirectories(root.resolve("external-backups"));
        Path external1 = Files.writeString(externalBackupDir.resolve("opermand-server.jar.bak.100"), "e1");
        Path external2 = Files.writeString(externalBackupDir.resolve("opermand-server.jar.bak.200"), "e2");
        Path linkedBackupDir = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(
            root.resolve("linked-backups"), externalBackupDir
        );
        try {
            PortalReleaseUpdater.pruneOldBackups(linkedBackupDir, "opermand-server.jar", 1);
            assertThat(Files.exists(external1)).isTrue();
            assertThat(Files.exists(external2)).isTrue();
        } finally {
            Files.deleteIfExists(linkedBackupDir);
        }
    }

    @FunctionalInterface
    private interface StubExchange {
        StubResponse handle(HttpRequest request, int callIndex) throws IOException, InterruptedException;
    }

    private record StubResponse(int status, Map<String, List<String>> headers, byte[] body) {
        static StubResponse of(int status, Map<String, List<String>> headers, byte[] body) {
            return new StubResponse(status, headers, body);
        }
    }

    private static final class StubHttpClient extends HttpClient {
        private final StubExchange exchange;
        private final AtomicBoolean closedFlag;
        private final AtomicInteger calls = new AtomicInteger();

        StubHttpClient(StubExchange exchange, AtomicBoolean closedFlag) {
            this.exchange = exchange;
            this.closedFlag = closedFlag;
        }

        @Override
        public void close() {
            closedFlag.set(true);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler) throws IOException, InterruptedException {
            StubResponse stub = exchange.handle(request, calls.incrementAndGet());
            HttpHeaders headers = HttpHeaders.of(stub.headers(), (_, _) -> true);
            T parsedBody;
            if (stub.body() == null) {
                parsedBody = null;
            } else {
                HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
                    @Override
                    public int statusCode() {
                        return stub.status();
                    }

                    @Override
                    public HttpHeaders headers() {
                        return headers;
                    }

                    @Override
                    public Version version() {
                        return Version.HTTP_1_1;
                    }
                };
                HttpResponse.BodySubscriber<T> subscriber = bodyHandler.apply(info);
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                        // Single-chunk payload is delivered immediately below.
                    }

                    @Override
                    public void cancel() {
                        // No-op in stub.
                    }
                });
                if (stub.body().length > 0) {
                    subscriber.onNext(List.of(ByteBuffer.wrap(stub.body())));
                }
                subscriber.onComplete();
                parsedBody = subscriber.getBody().toCompletableFuture().join();
            }
            return new HttpResponse<>() {
                @Override
                public int statusCode() {
                    return stub.status();
                }

                @Override
                public HttpRequest request() {
                    return request;
                }

                @Override
                public Optional<HttpResponse<T>> previousResponse() {
                    return Optional.empty();
                }

                @Override
                public HttpHeaders headers() {
                    return headers;
                }

                @Override
                public T body() {
                    return parsedBody;
                }

                @Override
                public Optional<SSLSession> sslSession() {
                    return Optional.empty();
                }

                @Override
                public URI uri() {
                    return request.uri();
                }

                @Override
                public Version version() {
                    return Version.HTTP_1_1;
                }
            };
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request,
            HttpResponse.BodyHandler<T> bodyHandler,
            HttpResponse.PushPromiseHandler<T> pushPromiseHandler
        ) {
            throw new UnsupportedOperationException();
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4300")
    @Test
    @DisplayName("malformed redirect Location URI maps to 502 RELEASE_DOWNLOAD_FAILED instead of leaking HTTP 500")
    void malformedRedirectLocationMapsToBadGatewayDownloadFailed(@TempDir Path root) throws Exception {
        Path jarDir = Files.createDirectories(root.resolve("lib"));
        Path currentJar = Files.write(jarDir.resolve("opermand-server.jar"), buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication"));
        StartupFailureGuard guard = new StartupFailureGuard(root.resolve("data"));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dl/", ex -> {
            ex.getResponseHeaders().set("Location", "http://bad host/%ZZ");
            respond(ex, 302, new byte[0]);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/dl/";
            try (PortalReleaseUpdater updater = updater(
                _ -> available("3.3.0", "3.4.0"),
                List.of(),
                SupervisorKind.SYSTEMD,
                guard,
                currentJar,
                baseUrl
            )) {
                assertThatThrownBy(() -> updater.triggerUpdate("v3.4.0"))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> {
                        AdminApiException apiEx = (AdminApiException) ex;
                        assertThat(apiEx.status()).isEqualTo(org.springframework.http.HttpStatus.BAD_GATEWAY);
                        assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                    });
            }
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4301")
    @Test
    @DisplayName("backupJar link/junction, pending marker write failure, and unsafe backup candidate in pruneOldBackups map cleanly without HTTP 500 leaks")
    void backupLinkMarkerFailureAndPruneLinkMapToAdminApiExceptions(@TempDir Path root) throws Exception {
        byte[] newJarBytes = buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication");
        String newSha = StreamDigest.sha256().update(newJarBytes).finishSha256().hex();
        String checksums = newSha + "  opermand-server.jar\n";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dl/v3.4.0/SHA256SUMS.txt", ex -> respond(ex, 200, checksums.getBytes(StandardCharsets.UTF_8)));
        server.createContext("/dl/v3.4.0/opermand-server.jar", ex -> respond(ex, 200, newJarBytes));
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/dl/";

            // 1. Pre-existing symlink/NTFS junction at backupJar location maps to 409 SYMLINK_NOT_ALLOWED (never raw UnsafeStorageException / 500)
            Path case1Dir = Files.createDirectories(root.resolve("case1-lib"));
            Path currentJar1 = Files.write(case1Dir.resolve("opermand-server.jar"), buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication"));
            Path outsideCanaryDir = Files.createDirectories(root.resolve("outside-canary"));
            Path canaryFile = Files.writeString(outsideCanaryDir.resolve("canary.txt"), "intact", StandardCharsets.UTF_8);
            Path backupLink = case1Dir.resolve("opermand-server.jar.bak." + FIXED_CLOCK.instant().getEpochSecond());
            io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(backupLink, outsideCanaryDir);

            try (PortalReleaseUpdater updater1 = updater(
                _ -> available("3.3.0", "3.4.0"),
                List.of(),
                SupervisorKind.SYSTEMD,
                new StartupFailureGuard(root.resolve("case1-data")),
                currentJar1,
                baseUrl
            )) {
                assertThatThrownBy(() -> updater1.triggerUpdate("v3.4.0"))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> {
                        AdminApiException apiEx = (AdminApiException) ex;
                        assertThat(apiEx.status()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.SYMLINK_NOT_ALLOWED.code());
                    });
            }
            assertThat(Files.readString(canaryFile, StandardCharsets.UTF_8)).isEqualTo("intact");

            // 2. StartupFailureGuard.writePending failure (directory occupying marker path) maps to 502 RELEASE_DOWNLOAD_FAILED (never UncheckedIOException / 500)
            Path case2Dir = Files.createDirectories(root.resolve("case2-lib"));
            Path currentJar2 = Files.write(case2Dir.resolve("opermand-server.jar"), buildSyntheticBootJar("io.github.jaeseongs95.opermand.server.PortalServerApplication"));
            Path case2Data = Files.createDirectories(root.resolve("case2-data"));
            Files.createDirectories(case2Data.resolve("environment-change.pending"));

            try (PortalReleaseUpdater updater2 = updater(
                _ -> available("3.3.0", "3.4.0"),
                List.of(),
                SupervisorKind.SYSTEMD,
                new StartupFailureGuard(case2Data),
                currentJar2,
                baseUrl
            )) {
                assertThatThrownBy(() -> updater2.triggerUpdate("v3.4.0"))
                    .isInstanceOf(AdminApiException.class)
                    .satisfies(ex -> {
                        AdminApiException apiEx = (AdminApiException) ex;
                        assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(apiEx.code()).isEqualTo(SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                    });
            }

            // 3. pruneOldBackups skips link/junction candidates without throwing and still prunes excess regular backups
            Path case3Dir = Files.createDirectories(root.resolve("case3-lib"));
            Path outsidePruneDir = Files.createDirectories(root.resolve("outside-prune"));
            Path pruneCanary = Files.writeString(outsidePruneDir.resolve("stay.txt"), "safe", StandardCharsets.UTF_8);
            Path linkCandidate = case3Dir.resolve("opermand-server.jar.bak.9999999999");
            io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(linkCandidate, outsidePruneDir);
            Files.writeString(case3Dir.resolve("opermand-server.jar.bak.1000"), "b1", StandardCharsets.UTF_8);
            Files.writeString(case3Dir.resolve("opermand-server.jar.bak.2000"), "b2", StandardCharsets.UTF_8);
            Files.writeString(case3Dir.resolve("opermand-server.jar.bak.3000"), "b3", StandardCharsets.UTF_8);

            PortalReleaseUpdater.pruneOldBackups(case3Dir, "opermand-server.jar", 1);

            assertThat(Files.exists(case3Dir.resolve("opermand-server.jar.bak.1000"))).isFalse();
            assertThat(Files.exists(case3Dir.resolve("opermand-server.jar.bak.2000"))).isFalse();
            assertThat(Files.isRegularFile(case3Dir.resolve("opermand-server.jar.bak.3000"))).isTrue();
            assertThat(Files.readString(pruneCanary, StandardCharsets.UTF_8)).isEqualTo("safe");
        } finally {
            server.stop(0);
        }
    }

    private static final ScheduledFuture<Boolean> NO_OP_FUTURE = new ScheduledFuture<>() {
        @Override
        public long getDelay(@NonNull TimeUnit unit) {
            return 0L;
        }

        @Override
        public int compareTo(@NonNull Delayed other) {
            return 0;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return true;
        }

        @Override
        public Boolean get() {
            return Boolean.TRUE;
        }

        @Override
        public Boolean get(long timeout, @NonNull TimeUnit unit) {
            return Boolean.TRUE;
        }
    };

    private static SelfUpdateResult runPinnedHostRedirectChain(
        byte[] validJar,
        byte[] checksumBytes,
        StartupFailureGuard guard,
        Path redirectTargetJar
    ) {
        StubHttpClient redirectChainClient = new StubHttpClient((req, call) -> {
            String path = req.uri().getPath();
            if (path.endsWith("/SHA256SUMS.txt")) {
                return switch (call) {
                    case 1 -> StubResponse.of(301, Map.of("Location", List.of("https://objects.githubusercontent.com/step2/SHA256SUMS.txt")), new byte[0]);
                    case 2 -> StubResponse.of(303, Map.of("Location", List.of("https://release-assets.githubusercontent.com/step3/SHA256SUMS.txt")), new byte[0]);
                    case 3 -> StubResponse.of(308, Map.of("Location", List.of("https://github.com/step4/SHA256SUMS.txt")), new byte[0]);
                    default -> StubResponse.of(200, Map.of(), checksumBytes);
                };
            }
            if (path.endsWith("/opermand-server.jar") && call == 5) {
                return StubResponse.of(307, Map.of("Location", List.of("https://objects.githubusercontent.com/final/opermand-server.jar")), new byte[0]);
            }
            return StubResponse.of(200, Map.of(), validJar);
        }, new AtomicBoolean());
        PortalReleaseUpdater redirectChainUpdater = new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            redirectChainClient,
            redirectTargetJar,
            null
        );
        return redirectChainUpdater.triggerUpdate("v3.4.0");
    }

    private static PortalReleaseUpdater newInterruptedUpdater(StartupFailureGuard guard, Path currentJar) {
        StubHttpClient interruptingClient = new StubHttpClient((_, _) -> {
            throw new InterruptedException("simulated interrupt");
        }, new AtomicBoolean());
        return new PortalReleaseUpdater(
            _ -> available("3.3.0", "3.4.0"),
            reason -> new RestartOutcome.Accepted(75, reason),
            new RestartGate(List.of()),
            guard,
            SupervisorKind.SYSTEMD,
            immediateScheduler(),
            FIXED_CLOCK,
            interruptingClient,
            currentJar,
            null
        );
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
            public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) {
                if (failOnSchedule) {
                    throw new IllegalStateException("scheduler unavailable");
                }
                if (runInline) {
                    task.run();
                }
                return null;
            }

            @Override
            public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                if (failOnSchedule) {
                    throw new IllegalStateException("scheduler unavailable");
                }
                if (runInline) {
                    task.run();
                }
                return NO_OP_FUTURE;
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) {
                throw new UnsupportedOperationException();
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) {
                throw new UnsupportedOperationException();
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) {
                throw new UnsupportedOperationException();
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
