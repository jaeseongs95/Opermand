package io.github.jaeseongs95.opermand.server.lifecycle;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.domain.release.SemanticVersion;
import io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry;
import io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceState;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseUpdatePort;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * Hardened one-click release self-updater backed by GitHub Releases + {@code SHA256SUMS.txt} verification,
 * Boot executable JAR validation, {@link StartupFailureGuard} rollback markers, and supervised restart exit code {@code 75}.
 */
public class PortalReleaseUpdater implements ReleaseUpdatePort, AutoCloseable {

    public static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/jaeseongs95/Opermand/releases/download/";
    private static final String ASSET_JAR_NAME = "opermand-server.jar";
    private static final String ASSET_CHECKSUMS_NAME = "SHA256SUMS.txt";
    private static final String EXPECTED_START_CLASS = "io.github.jaeseongs95.opermand.server.PortalServerApplication";
    private static final String EXPECTED_MAIN_CLASS = "org.springframework.boot.loader.launch.JarLauncher";
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_CHECKSUMS_BYTES = 64 * 1024;
    private static final long MAX_JAR_BYTES = 256L * 1024L * 1024L;
    private static final long RESTART_DELAY_MILLIS = 300L;
    static final int MAX_RETAINED_BACKUPS = 2;
    private static final Set<String> PINNED_RELEASE_HOSTS = Set.of(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    );
    private static final Pattern SEMVER = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)$");
    private static final int SHA256_HEX_LEN = 64;
    private static final Logger LOG = LoggerFactory.getLogger(PortalReleaseUpdater.class);

    private final ReleaseCheckPort releaseCheck;
    private final RestartRequester restartRequester;
    private final RestartGate restartGate;
    private final StartupFailureGuard failureGuard;
    private final SupervisorKind supervisor;
    private final TaskScheduler taskScheduler;
    private final Clock clock;
    private final HttpClient httpClient;
    private final Path targetJarOverride;
    private final URI downloadBaseUri;
    private final boolean customDownloadBase;
    private final boolean ownsHttpClient;
    private final AtomicBoolean updating = new AtomicBoolean(false);

    public PortalReleaseUpdater(
        ReleaseCheckPort releaseCheck,
        RestartRequester restartRequester,
        RestartGate restartGate,
        StartupFailureGuard failureGuard,
        SystemdEntry systemdEntry,
        Environment environment,
        TaskScheduler taskScheduler,
        Clock clock
    ) {
        this(
            releaseCheck,
            restartRequester,
            restartGate,
            failureGuard,
            systemdEntry.detectSupervisor(environment, WindowsServiceState.DEFAULT.isActive()),
            taskScheduler,
            clock,
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build(),
            null,
            null,
            true
        );
    }

    public PortalReleaseUpdater(
        ReleaseCheckPort releaseCheck,
        RestartRequester restartRequester,
        RestartGate restartGate,
        StartupFailureGuard failureGuard,
        SupervisorKind supervisor,
        TaskScheduler taskScheduler,
        Clock clock,
        HttpClient httpClient,
        Path targetJarOverride,
        URI downloadBaseUriOverride
    ) {
        this(
            releaseCheck,
            restartRequester,
            restartGate,
            failureGuard,
            supervisor,
            taskScheduler,
            clock,
            httpClient,
            targetJarOverride,
            downloadBaseUriOverride,
            false
        );
    }

    private PortalReleaseUpdater(
        ReleaseCheckPort releaseCheck,
        RestartRequester restartRequester,
        RestartGate restartGate,
        StartupFailureGuard failureGuard,
        SupervisorKind supervisor,
        TaskScheduler taskScheduler,
        Clock clock,
        HttpClient httpClient,
        Path targetJarOverride,
        URI downloadBaseUriOverride,
        boolean ownsHttpClient
    ) {
        this.releaseCheck = Objects.requireNonNull(releaseCheck, "releaseCheck");
        this.restartRequester = Objects.requireNonNull(restartRequester, "restartRequester");
        this.restartGate = Objects.requireNonNull(restartGate, "restartGate");
        this.failureGuard = Objects.requireNonNull(failureGuard, "failureGuard");
        this.supervisor = Objects.requireNonNull(supervisor, "supervisor");
        this.taskScheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.targetJarOverride = targetJarOverride;
        this.customDownloadBase = downloadBaseUriOverride != null;
        this.downloadBaseUri = downloadBaseUriOverride != null
            ? ensureTrailingSlash(downloadBaseUriOverride)
            : URI.create(DEFAULT_DOWNLOAD_BASE_URL);
        this.ownsHttpClient = ownsHttpClient;
    }

    @Override
    @PreDestroy
    public void close() {
        if (ownsHttpClient) {
            httpClient.close();
        }
    }

    @Override
    public SelfUpdateCapability capability() {
        if (supervisor == SupervisorKind.WINDOWS_SERVICE && targetJarOverride == null) {
            return new SelfUpdateCapability(false, SelfUpdateReason.WINDOWS_SERVICE_MANUAL_UPDATE.code());
        }
        if (supervisor == SupervisorKind.NONE && targetJarOverride == null) {
            return new SelfUpdateCapability(false, SelfUpdateReason.NO_SUPERVISOR.code());
        }
        JarResolution jar = resolveAndValidateTargetJar();
        if (!(jar instanceof JarResolution.Ready)) {
            return new SelfUpdateCapability(false, ((JarResolution.Unavailable) jar).reason());
        }
        return new SelfUpdateCapability(true, SelfUpdateReason.READY.code());
    }

    @Override
    public SelfUpdateResult triggerUpdate(String expectedTag) {
        if (!updating.compareAndSet(false, true)) {
            throw new AdminApiException(HttpStatus.CONFLICT, SelfUpdateReason.UPDATE_IN_PROGRESS.code());
        }
        boolean restartScheduled = false;
        Path tempJar = null;
        try {
            SelfUpdateCapability cap = capability();
            if (!cap.supported()) {
                throw new AdminApiException(HttpStatus.CONFLICT, cap.reason());
            }
            List<String> blockers = restartGate.activeBlockers();
            if (!blockers.isEmpty()) {
                throw new AdminApiException(HttpStatus.CONFLICT, SelfUpdateReason.RESTART_BUSY.code());
            }
            ReleaseCheckPort.ReleaseStatusView release = releaseCheck.check(true);
            String currentVer = normalizeVersion(release.currentVersion());
            String latestVer = normalizeVersion(release.latestVersion());
            if (!release.updateAvailable() || currentVer == null || latestVer == null || compareSemver(latestVer, currentVer) <= 0) {
                throw new AdminApiException(HttpStatus.CONFLICT, SelfUpdateReason.NO_UPDATE_AVAILABLE.code());
            }
            String tag = "v" + latestVer;
            if (expectedTag != null) {
                String normalizedExpected = normalizeVersion(expectedTag);
                if (normalizedExpected == null || !normalizedExpected.equals(latestVer)) {
                    throw new AdminApiException(HttpStatus.CONFLICT, SelfUpdateReason.RELEASE_VERSION_CHANGED.code());
                }
            }

            JarResolution.Ready resolved = (JarResolution.Ready) resolveAndValidateTargetJar();
            Path targetJar = resolved.jarPath();
            Path jarDir = resolved.jarDir();

            URI checksumsUri = downloadBaseUri.resolve(tag + "/" + ASSET_CHECKSUMS_NAME);
            URI jarUri = downloadBaseUri.resolve(tag + "/" + ASSET_JAR_NAME);

            String checksumsText = downloadText(checksumsUri);
            byte[] expectedSha256 = parseExpectedSha256(checksumsText, ASSET_JAR_NAME);

            tempJar = Files.createTempFile(jarDir, ".opermand-update-", ".jar.tmp");
            byte[] actualSha256 = downloadFileAndDigest(jarUri, tempJar);
            if (!MessageDigest.isEqual(expectedSha256, actualSha256)) {
                throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_CHECKSUM_MISMATCH.code());
            }
            verifyBootExecutableJar(tempJar);

            // Re-check blockers right before swapping binaries.
            if (!restartGate.activeBlockers().isEmpty()) {
                throw new AdminApiException(HttpStatus.CONFLICT, SelfUpdateReason.RESTART_BUSY.code());
            }

            Path backupJar = jarDir.resolve(targetJar.getFileName().toString() + ".bak." + clock.instant().getEpochSecond());
            PrivateFileVault.requireNoLinkOrReparseInChain(backupJar);
            Path tempBackup = Files.createTempFile(jarDir, ".opermand-bak-", ".jar.tmp");
            try {
                try (InputStream in = Files.newInputStream(targetJar, LinkOption.NOFOLLOW_LINKS);
                     OutputStream out = Files.newOutputStream(tempBackup, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    in.transferTo(out);
                }
                fsyncFile(tempBackup);
                atomicReplace(tempBackup, backupJar);
            } catch (IOException backupEx) {
                try {
                    Files.deleteIfExists(tempBackup);
                } catch (IOException cleanupEx) {
                    backupEx.addSuppressed(cleanupEx);
                }
                throw backupEx;
            }
            failureGuard.writePending(targetJar, backupJar);
            pruneOldBackups(jarDir, targetJar.getFileName().toString(), MAX_RETAINED_BACKUPS, backupJar);
            try {
                atomicReplace(tempJar, targetJar);
            } catch (IOException moveEx) {
                try {
                    Files.deleteIfExists(failureGuard.markerPath());
                } catch (IOException cleanupEx) {
                    moveEx.addSuppressed(cleanupEx);
                    LOG.warn("Failed to remove pending marker after aborted JAR swap", cleanupEx);
                }
                try {
                    Files.deleteIfExists(backupJar);
                } catch (IOException cleanupEx) {
                    moveEx.addSuppressed(cleanupEx);
                    LOG.warn("Failed to remove orphan backup JAR after aborted JAR swap", cleanupEx);
                }
                throw moveEx;
            }
            LOG.info("Verified & staged release v{} at {}; scheduling supervised restart", latestVer, targetJar);
            try {
                taskScheduler.schedule(() -> {
                    boolean restartAccepted = false;
                    try {
                        RestartOutcome outcome = restartRequester.requestRestart(RestartReason.RELEASE_UPGRADE);
                        if (outcome instanceof RestartOutcome.Refused(RestartRefusalReason reason, List<String> activeBlockers)) {
                            LOG.error("Scheduled release upgrade restart refused ({}): blockers={}", reason, activeBlockers);
                        } else {
                            restartAccepted = true;
                        }
                    } catch (RuntimeException ex) {
                        LOG.error("Scheduled release upgrade restart threw exception", ex);
                    } finally {
                        if (!restartAccepted) {
                            rollbackFailedUpdate(targetJar, backupJar);
                        }
                    }
                }, clock.instant().plusMillis(RESTART_DELAY_MILLIS));
            } catch (RuntimeException scheduleEx) {
                rollbackFailedUpdate(targetJar, backupJar);
                throw scheduleEx;
            }
            restartScheduled = true;
            return new SelfUpdateResult(
                SelfUpdateReason.RESTARTING.code(),
                currentVer,
                latestVer,
                "Release " + tag + " verified and installed; service restart scheduled.",
                true
            );
        } catch (UnsafeStorageException ex) {
            String reason = mapUnsafeStorageReason(ex);
            LOG.warn("Self-update storage safety failure ({})", reason, ex);
            throw new AdminApiException(HttpStatus.CONFLICT, reason, ex);
        } catch (IOException | UncheckedIOException ex) {
            LOG.warn("Self-update I/O failure", ex);
            throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code(), ex);
        } finally {
            if (tempJar != null && !restartScheduled) {
                try {
                    Files.deleteIfExists(tempJar);
                } catch (IOException cleanupEx) {
                    LOG.warn("Could not clean temporary staged JAR '{}'", tempJar, cleanupEx);
                }
            }
            if (!restartScheduled) {
                updating.set(false);
            }
        }
    }

    private JarResolution resolveAndValidateTargetJar() {
        Path rawTarget = targetJarOverride != null ? targetJarOverride : resolveRunningJarPath();
        if (rawTarget == null) {
            return new JarResolution.Unavailable(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());
        }
        Path jarPath = rawTarget.toAbsolutePath().normalize();
        Path jarDir = jarPath.getParent();
        if (jarDir == null) {
            return new JarResolution.Unavailable(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());
        }
        PrivateFileVault vault = PrivateFileVault.defaultVault();
        try {
            vault.requireDirectoryNonLink(jarDir);
            vault.requireRegularNonLink(jarPath);
        } catch (UnsafeStorageException ex) {
            String reason = mapUnsafeStorageReason(ex);
            LOG.debug("Target JAR '{}' rejected by storage safety check ({})", jarPath, ex.reasonKind(), ex);
            return new JarResolution.Unavailable(reason);
        } catch (IOException ex) {
            LOG.debug("Target JAR '{}' could not be resolved", jarPath, ex);
            return new JarResolution.Unavailable(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());
        }
        if (!jarPath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return new JarResolution.Unavailable(SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code());
        }
        if (!Files.isWritable(jarDir) || !Files.isWritable(jarPath)) {
            return new JarResolution.Unavailable(SelfUpdateReason.TARGET_JAR_NOT_WRITABLE.code());
        }
        return new JarResolution.Ready(jarPath, jarDir);
    }

    private static String mapUnsafeStorageReason(UnsafeStorageException ex) {
        return ex.reasonKind() == UnsafeStorageException.Reason.LINK_OR_REPARSE
            ? SelfUpdateReason.SYMLINK_NOT_ALLOWED.code()
            : SelfUpdateReason.TARGET_JAR_NOT_RESOLVED.code();
    }

    private static Path resolveRunningJarPath() {
        try {
            var source = PortalReleaseUpdater.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            return parseCodeSourceSpec(source.getLocation().toString());
        } catch (SecurityException ex) {
            LOG.debug("Could not resolve running JAR location from CodeSource", ex);
            return null;
        }
    }

    static Path parseCodeSourceSpec(String spec) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        try {
            if (spec.startsWith("jar:")) {
                String inner = spec.substring("jar:".length());
                if (inner.startsWith("nested:")) {
                    inner = inner.substring("nested:".length());
                    int bang = firstJarDelimiter(inner);
                    if (bang >= 0) {
                        inner = inner.substring(0, bang);
                    }
                    if (!inner.startsWith("file:")) {
                        inner = "file:" + inner;
                    }
                    return pathIfJar(URI.create(inner));
                }
                int bang = inner.indexOf("!/");
                String outer = bang >= 0 ? inner.substring(0, bang) : inner;
                return pathIfJar(URI.create(outer));
            }
            URI direct = URI.create(spec);
            if ("file".equalsIgnoreCase(direct.getScheme())) {
                return pathIfJar(direct);
            }
            return null;
        } catch (IllegalArgumentException | FileSystemNotFoundException | SecurityException ex) {
            LOG.debug("Could not parse CodeSource location '{}'", spec, ex);
            return null;
        }
    }

    private static int firstJarDelimiter(String inner) {
        int slashBang = inner.indexOf("/!");
        int bangSlash = inner.indexOf("!/");
        if (slashBang < 0) {
            return bangSlash;
        }
        if (bangSlash < 0) {
            return slashBang;
        }
        return Math.min(slashBang, bangSlash);
    }

    private static Path pathIfJar(URI fileUri) {
        if (!"file".equalsIgnoreCase(fileUri.getScheme())) {
            return null;
        }
        String rawAuthority = fileUri.getRawAuthority();
        if (rawAuthority != null && !rawAuthority.isEmpty()) {
            return null;
        }
        String uriPath = fileUri.getPath();
        if (PrivateFileVault.isUncOrDevicePath(uriPath)) {
            return null;
        }
        Path p = Path.of(fileUri).toAbsolutePath().normalize();
        if (PrivateFileVault.isUncOrDevicePath(p.toString())) {
            return null;
        }
        return p.getFileName() != null && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar") ? p : null;
    }

    private String downloadText(URI initialUri) throws IOException {
        HttpResponse<InputStream> response = openWithSafeRedirects(initialUri, Duration.ofSeconds(30));
        try (InputStream in = response.body()) {
            byte[] buf = new byte[4096];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.min(MAX_CHECKSUMS_BYTES, 8192));
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_CHECKSUMS_BYTES) {
                    throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_ASSET_TOO_LARGE.code());
                }
                out.write(buf, 0, read);
            }
            try {
                return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
            } catch (CharacterCodingException ex) {
                throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_CHECKSUMS_INVALID.code(), ex);
            }
        }
    }

    private byte[] downloadFileAndDigest(URI initialUri, Path dest) throws IOException {
        HttpResponse<InputStream> response = openWithSafeRedirects(initialUri, Duration.ofSeconds(120));
        StreamDigest digester = StreamDigest.sha256();
        byte[] buf = new byte[16 * 1024];
        long total = 0L;
        try (InputStream in = response.body();
             OutputStream out = Files.newOutputStream(
                 dest,
                 StandardOpenOption.CREATE,
                 StandardOpenOption.TRUNCATE_EXISTING,
                 StandardOpenOption.WRITE,
                 LinkOption.NOFOLLOW_LINKS
             )) {
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_JAR_BYTES) {
                    throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_ASSET_TOO_LARGE.code());
                }
                digester.update(buf, 0, read);
                out.write(buf, 0, read);
            }
        }
        fsyncFile(dest);
        return HexFormat.of().parseHex(digester.finishSha256().hex());
    }

    static void fsyncFile(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        } catch (IOException readEx) {
            try (FileChannel rw = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                rw.force(true);
            } catch (IOException writeEx) {
                writeEx.addSuppressed(readEx);
                throw writeEx;
            }
        }
    }

    private HttpResponse<InputStream> openWithSafeRedirects(URI initialUri, Duration timeout) throws IOException {
        URI current = initialUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            validateDownloadUri(current);
            HttpRequest request = HttpRequest.newBuilder(current)
                .timeout(timeout)
                .header(HttpHeaders.USER_AGENT, "Opermand-SelfUpdater/1.0")
                .GET()
                .build();
            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code(), ex);
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return response;
            }
            InputStream body = response.body();
            if (body != null) {
                body.close();
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = response.headers().firstValue(HttpHeaders.LOCATION).orElse(null);
                if (location == null || location.isBlank()) {
                    throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
                }
                try {
                    current = current.resolve(location.trim());
                } catch (IllegalArgumentException ex) {
                    throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code(), ex);
                }
                continue;
            }
            throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
        }
        throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_DOWNLOAD_FAILED.code());
    }

    private void validateDownloadUri(URI uri) {
        validateDownloadUri(uri, customDownloadBase ? downloadBaseUri : null);
    }

    static void validateDownloadUri(URI uri, URI customDownloadBaseUri) {
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (uri.getRawUserInfo() != null) {
            throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        }
        if (customDownloadBaseUri != null) {
            String baseScheme = customDownloadBaseUri.getScheme() != null ? customDownloadBaseUri.getScheme().toLowerCase(Locale.ROOT) : "";
            String baseHost = customDownloadBaseUri.getHost() != null ? customDownloadBaseUri.getHost().toLowerCase(Locale.ROOT) : "";
            if (!baseScheme.equals(scheme) || !baseHost.equals(host) || customDownloadBaseUri.getPort() != uri.getPort()) {
                throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_HOST_REJECTED.code());
            }
            return;
        }
        int port = uri.getPort();
        if (!"https".equals(scheme) || !PINNED_RELEASE_HOSTS.contains(host) || (port != -1 && port != 443)) {
            throw new AdminApiException(HttpStatus.BAD_GATEWAY, SelfUpdateReason.RELEASE_HOST_REJECTED.code());
        }
    }

    static byte[] parseExpectedSha256(String checksumsText, String assetName) {
        if (checksumsText == null || checksumsText.isBlank()) {
            throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_CHECKSUMS_INVALID.code());
        }
        String matchedHex = null;
        for (String line : checksumsText.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            ParsedChecksumLine parsed = parseChecksumLine(trimmed);
            if (parsed == null) {
                continue;
            }
            String hex = parsed.hex();
            String path = parsed.assetPath();
            if (assetName.equals(path) || path.endsWith("/" + assetName)) {
                if (matchedHex != null) {
                    throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_CHECKSUMS_INVALID.code());
                }
                matchedHex = hex;
            }
        }
        if (matchedHex == null) {
            throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_CHECKSUMS_INVALID.code());
        }
        return HexFormat.of().parseHex(matchedHex);
    }

    private static ParsedChecksumLine parseChecksumLine(String trimmed) {
        if (trimmed.length() <= SHA256_HEX_LEN) {
            return null;
        }
        for (int i = 0; i < SHA256_HEX_LEN; i++) {
            char c = trimmed.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return null;
            }
        }
        int idx = SHA256_HEX_LEN;
        if (!Character.isWhitespace(trimmed.charAt(idx))) {
            return null;
        }
        while (idx < trimmed.length() && Character.isWhitespace(trimmed.charAt(idx))) {
            idx++;
        }
        if (idx < trimmed.length() && trimmed.charAt(idx) == '*') {
            idx++;
        }
        if (idx >= trimmed.length()) {
            return null;
        }
        String assetPath = trimmed.substring(idx).trim();
        if (assetPath.isEmpty()) {
            return null;
        }
        return new ParsedChecksumLine(trimmed.substring(0, SHA256_HEX_LEN).toLowerCase(Locale.ROOT), assetPath);
    }

    private record ParsedChecksumLine(String hex, String assetPath) {
    }

    private static void verifyBootExecutableJar(Path jarFile) {
        try (ZipFile zip = new ZipFile(jarFile.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry manifestEntry = zip.getEntry("META-INF/MANIFEST.MF");
            if (manifestEntry == null) {
                throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_JAR_INVALID.code());
            }
            try (InputStream in = zip.getInputStream(manifestEntry)) {
                Manifest manifest = new Manifest(in);
                Attributes attrs = manifest.getMainAttributes();
                String mainClass = attrs.getValue("Main-Class");
                String startClass = attrs.getValue("Start-Class");
                if (!EXPECTED_MAIN_CLASS.equals(mainClass) || !EXPECTED_START_CLASS.equals(startClass)) {
                    throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_JAR_INVALID.code());
                }
            }
        } catch (IOException ex) {
            throw new AdminApiException(HttpStatus.UNPROCESSABLE_CONTENT, SelfUpdateReason.RELEASE_JAR_INVALID.code(), ex);
        }
    }

    private void rollbackFailedUpdate(Path targetJar, Path backupJar) {
        boolean restored = false;
        try {
            PrivateFileVault vault = PrivateFileVault.defaultVault();
            PrivateFileVault.requireNoLinkOrReparseInChain(targetJar);
            vault.requireRegularNonLink(targetJar);
            vault.requireRegularNonLink(backupJar);
            atomicReplace(backupJar, targetJar);
            restored = true;
            LOG.warn("Rolled back failed self-update from '{}' to '{}'", backupJar, targetJar);
        } catch (IOException | UnsafeStorageException rollbackEx) {
            LOG.error("Failed to restore backup JAR '{}' to '{}'", backupJar, targetJar, rollbackEx);
        } finally {
            if (restored) {
                failureGuard.clearPendingOnHealthyStartup();
            }
            updating.set(false);
        }
    }

    static void pruneOldBackups(Path jarDir, String jarFileName, int maxKeep) {
        pruneOldBackups(jarDir, jarFileName, maxKeep, null);
    }

    static void pruneOldBackups(Path jarDir, String jarFileName, int maxKeep, Path protectedBackup) {
        if (jarDir == null || jarFileName == null || jarFileName.isBlank() || maxKeep < 1) {
            return;
        }
        try {
            PrivateFileVault.requireNoLinkOrReparseInChain(jarDir);
        } catch (IOException | UnsafeStorageException ex) {
            LOG.warn("Skipping JAR backup pruning because '{}' failed link safety verification", jarDir, ex);
            return;
        }
        if (!Files.isDirectory(jarDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path normalizedProtected = protectedBackup != null ? protectedBackup.toAbsolutePath().normalize() : null;
        String prefix = jarFileName + ".bak.";
        List<Path> backups = new java.util.ArrayList<>();
        boolean protectedPresent = false;
        try (var entries = Files.list(jarDir)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith(prefix)
                    && !Files.isSymbolicLink(entry)
                    && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        PrivateFileVault.requireNotLinkOrReparse(entry);
                    } catch (IOException | UnsafeStorageException unsafe) {
                        LOG.debug("Skipping unsafe JAR backup candidate '{}'", entry, unsafe);
                        continue;
                    }
                    if (normalizedProtected != null && normalizedProtected.equals(entry.toAbsolutePath().normalize())) {
                        protectedPresent = true;
                    } else {
                        backups.add(entry);
                    }
                }
            }
        } catch (IOException ex) {
            LOG.warn("Could not list JAR backups in '{}'", jarDir, ex);
            return;
        }
        backups.sort((left, right) -> {
            long leftEpoch = parseBackupEpoch(left.getFileName().toString(), prefix);
            long rightEpoch = parseBackupEpoch(right.getFileName().toString(), prefix);
            int cmp = Long.compare(rightEpoch, leftEpoch);
            if (cmp != 0) {
                return cmp;
            }
            return right.getFileName().toString().compareTo(left.getFileName().toString());
        });
        int retainOtherCount = protectedPresent ? Math.max(0, maxKeep - 1) : maxKeep;
        for (int i = retainOtherCount; i < backups.size(); i++) {
            try {
                Files.deleteIfExists(backups.get(i));
            } catch (IOException ex) {
                LOG.warn("Could not prune stale JAR backup '{}'", backups.get(i), ex);
            }
        }
    }

    private static long parseBackupEpoch(String fileName, String prefix) {
        String suffix = fileName.substring(prefix.length());
        try {
            return Long.parseLong(suffix);
        } catch (NumberFormatException ex) {
            LOG.debug("Ignoring non-numeric JAR backup suffix '{}' in '{}'", suffix, fileName, ex);
            return Long.MIN_VALUE;
        }
    }

    private static void atomicReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            LOG.debug("Atomic move not supported from '{}' to '{}'; falling back to standard replace", source, target, ex);
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static URI ensureTrailingSlash(URI uri) {
        String text = uri.toString();
        return text.endsWith("/") ? uri : URI.create(text + "/");
    }

    private static String normalizeVersion(String tag) {
        if (tag == null) {
            return null;
        }
        String trimmed = tag.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        if (!SEMVER.matcher(trimmed).matches()) {
            return null;
        }
        return SemanticVersion.parse(trimmed)
            .map(SemanticVersion::normalized)
            .orElse(null);
    }

    private static int compareSemver(String left, String right) {
        SemanticVersion a = SemanticVersion.parse(left)
            .orElseThrow(() -> new IllegalArgumentException("Invalid semver: " + left));
        SemanticVersion b = SemanticVersion.parse(right)
            .orElseThrow(() -> new IllegalArgumentException("Invalid semver: " + right));
        return a.compareTo(b);
    }

    private sealed interface JarResolution permits JarResolution.Ready, JarResolution.Unavailable {
        record Ready(Path jarPath, Path jarDir) implements JarResolution {
        }

        record Unavailable(String reason) implements JarResolution {
        }
    }
}
