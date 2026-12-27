package io.github.jaeseongs95.opermand.server.lifecycle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Guards startup against broken environment changes via {@code <dataDir>/environment-change.pending}.
 *
 * <ul>
 *   <li>When startup fails and a pending marker exists with {@code attempts=0}, restores the backup file atomically, increments {@code attempts} to {@code 1},
 *       and returns exit code {@code 75} so the supervisor restarts with the previous known-good environment.
 *   <li>If startup still fails with {@code attempts >= 1}, or if no pending marker exists, returns exit code {@code 78} so systemd
 *       ({@code RestartPreventExitStatus=78}) stops restarting instead of looping infinitely.
 *   <li>On healthy startup, {@link #clearPendingOnHealthyStartup()} removes the pending marker.
 * </ul>
 */
public class StartupFailureGuard {

    public static final String PENDING_FILE_NAME = "environment-change.pending";

    private static final Logger LOG = LoggerFactory.getLogger(StartupFailureGuard.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_MARKER_BYTES = 32 * 1024;
    static final int MAX_RESTORE_BYTES = 2 * 1024 * 1024;
    private static final long MAX_JAR_RESTORE_BYTES = 256L * 1024 * 1024;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;

    private final Path markerPath;
    private final PrivateStorages privateStorages = PrivateFileVault.defaultStorages();

    public StartupFailureGuard(Path dataDir) {
        PrivateFileVault.requireLocalPath(dataDir);
        Path normalized = dataDir.toAbsolutePath().normalize();
        PrivateFileVault.requireLocalPath(normalized);
        this.markerPath = normalized.resolve(PENDING_FILE_NAME);
    }

    public Path markerPath() {
        return markerPath;
    }

    /** Returns {@code true} if a pending environment-change marker currently exists on a safe local non-link path. */
    public boolean hasPending() {
        try {
            PrivateFileVault.requireNoLinkOrReparseInChain(markerPath);
            return Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsafeStorageException ex) {
            LOG.warn("Refusing unsafe pending marker path '{}'", markerPath, ex);
            return false;
        }
    }

    /** Returns the normalized backup path referenced by the active pending marker, or empty if none is active/readable. */
    public Optional<Path> pendingBackupPath() {
        if (!hasPending()) {
            return Optional.empty();
        }
        try {
            return Optional.of(readMarker().backup().toAbsolutePath().normalize());
        } catch (IOException | IllegalArgumentException | UnsafeStorageException ex) {
            LOG.debug("Could not read pending backup path from marker '{}'", markerPath, ex);
            return Optional.empty();
        }
    }

    /** Writes a fresh pending marker ({@code attempts=0}) atomically before restarting after an environment change. */
    public void writePending(Path targetFile, Path backupFile) {
        Objects.requireNonNull(targetFile, "targetFile");
        Objects.requireNonNull(backupFile, "backupFile");
        try {
            PrivateFileVault.requireLocalPath(targetFile);
            PrivateFileVault.requireLocalPath(backupFile);
            Path normalizedTarget = targetFile.toAbsolutePath().normalize();
            Path normalizedBackup = backupFile.toAbsolutePath().normalize();
            PrivateFileVault.requireNoLinkOrReparseInChain(normalizedTarget);
            PrivateFileVault.requireNoLinkOrReparseInChain(normalizedBackup);
            writeMarker(normalizedTarget, normalizedBackup, 0);
        } catch (IOException | UnsafeStorageException ex) {
            IOException io = ex instanceof IOException ioEx ? ioEx : new IOException(ex.getMessage(), ex);
            throw new UncheckedIOException("Refusing unsafe path, symbolic link, or NTFS junction in pending marker paths", io);
        }
    }

    /**
     * Handles a startup failure. Restores the backup once when {@code attempts=0} and returns exit status {@code 75};
     * otherwise returns {@code 78} to prevent supervisor restart loops.
     */
    public int handleStartupFailure(Throwable failure) {
        if (!hasPending()) {
            LOG.error("Startup failed with no pending environment change; exiting with code {}", ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS, failure);
            return ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS;
        }
        PendingState state;
        try {
            state = readMarker();
        } catch (IOException | IllegalArgumentException | UnsafeStorageException ex) {
            LOG.error("Startup failed and pending marker '{}' could not be read; exiting with code {}", markerPath, ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS, ex);
            return ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS;
        }

        if (state.attempts() == 0 && Files.isRegularFile(state.backup(), LinkOption.NOFOLLOW_LINKS)) {
            try {
                atomicCopy(state.backup(), state.target());
                writeMarker(state.target(), state.backup(), 1);
                LOG.error("Startup failed after environment change; restored backup '{}' to '{}' and exiting with code {} for single retry",
                    state.backup(), state.target(), ExitCodeRestartRequester.RESTART_EXIT_STATUS, failure);
                return ExitCodeRestartRequester.RESTART_EXIT_STATUS;
            } catch (IOException | UncheckedIOException | UnsafeStorageException ex) {
                LOG.error("Failed to restore environment backup '{}' or update pending marker '{}'; exiting with code {}",
                    state.backup(), markerPath, ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS, ex);
                return ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS;
            }
        }

        LOG.error("Startup failed again after rollback (attempts={}); halting restart loop with exit code {}",
            state.attempts(), ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS, failure);
        return ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS;
    }

    /** Removes the pending marker once the server has started and passed readiness checks. */
    public void clearPendingOnHealthyStartup() {
        try {
            PrivateFileVault.requireNoLinkOrReparseInChain(markerPath);
            if (Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    PendingState state = readMarker();
                    String fileName = state.target().getFileName() != null ? state.target().getFileName().toString() : "";
                    if (fileName.endsWith(".jar")) {
                        PortalReleaseUpdater.pruneOldBackups(state.target().getParent(), fileName, PortalReleaseUpdater.MAX_RETAINED_BACKUPS, state.backup());
                    }
                } catch (IOException | IllegalArgumentException | UnsafeStorageException | UncheckedIOException ex) {
                    LOG.debug("Skipping JAR backup pruning while clearing pending marker '{}'", markerPath, ex);
                }
            }
            if (Files.deleteIfExists(markerPath)) {
                LOG.info("Cleared pending environment-change marker '{}' after healthy startup", markerPath);
            }
        } catch (IOException | UnsafeStorageException ex) {
            LOG.warn("Could not delete pending environment-change marker '{}'", markerPath, ex);
        }
    }

    private PendingState readMarker() throws IOException {
        PrivateFileVault vault = new PrivateFileVault(privateStorages);
        vault.requireRegularNonLink(markerPath);
        byte[] raw = vault.readBoundedRegularFile(markerPath, MAX_MARKER_BYTES);
        List<String> lines = List.of(decodeUtf8Strict(raw).split("\\R"));
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                values.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
            }
        }
        String target = values.get("target");
        String backup = values.get("backup");
        String attemptsRaw = values.get("attempts");
        if (target == null || target.isBlank() || backup == null || backup.isBlank() || attemptsRaw == null || attemptsRaw.isBlank()) {
            throw new IllegalArgumentException("Incomplete pending environment-change marker");
        }
        int attempts = Integer.parseInt(attemptsRaw);
        PrivateFileVault.requireLocalPath(target);
        PrivateFileVault.requireLocalPath(backup);
        return new PendingState(Path.of(target), Path.of(backup), attempts);
    }

    private void writeMarker(Path target, Path backup, int attempts) {
        String content = formatMarkerContent(target, backup, attempts);
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            Path parent = markerPath.getParent();
            if (parent != null) {
                vault.ensureDirectory(parent);
            }
            PrivateFileVault.requireNoLinkOrReparseInChain(markerPath);
            if (Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS)) {
                vault.requireRegularNonLink(markerPath);
            }
            Path tmp = markerPath.resolveSibling(PENDING_FILE_NAME + ".tmp-" + randomHex16());
            boolean moved = false;
            Throwable primaryFailure = null;
            try {
                try (FileChannel ch = privateStorages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                    writeAll(ch, content.getBytes(StandardCharsets.UTF_8));
                    ch.force(true);
                }
                atomicMove(tmp, markerPath);
                moved = true;
            } catch (IOException | RuntimeException | Error ex) {
                primaryFailure = ex;
                throw ex;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException cleanupEx) {
                        primaryFailure.addSuppressed(cleanupEx);
                    }
                }
            }
        } catch (IOException | UnsafeStorageException ex) {
            IOException io = ex instanceof IOException ioEx ? ioEx : new IOException(ex.getMessage(), ex);
            throw new UncheckedIOException("Failed to write pending environment-change marker: " + markerPath, io);
        }
    }

    private static String formatMarkerContent(Path target, Path backup, int attempts) {
        String targetText = target.toString();
        String backupText = backup.toString();
        if (targetText.indexOf('\r') >= 0 || targetText.indexOf('\n') >= 0
            || backupText.indexOf('\r') >= 0 || backupText.indexOf('\n') >= 0) {
            throw new UncheckedIOException(
                "Pending marker paths must not contain line breaks",
                new IOException("Pending marker path contains CR or LF")
            );
        }
        return "target=" + targetText + "\nbackup=" + backupText + "\nattempts=" + attempts + "\n";
    }

    private void atomicCopy(Path source, Path destination) throws IOException {
        atomicCopy(source, destination, maxRestoreBytes(source));
    }

    void atomicCopy(Path source, Path destination, long maxBytes) throws IOException {
        PrivateFileVault.requireLocalPath(source);
        PrivateFileVault.requireLocalPath(destination);
        PrivateFileVault vault = new PrivateFileVault(privateStorages);
        vault.requireRegularNonLink(source);
        Path normalizedDest = destination.toAbsolutePath().normalize();
        Path parent = normalizedDest.getParent();
        if (parent != null) {
            vault.ensureDirectory(parent);
        }
        PrivateFileVault.requireNoLinkOrReparseInChain(normalizedDest);
        if (Files.exists(normalizedDest, LinkOption.NOFOLLOW_LINKS)) {
            vault.requireRegularNonLink(normalizedDest);
        }
        Path tmp = normalizedDest.resolveSibling(normalizedDest.getFileName() + ".rollback.tmp-" + randomHex16());
        boolean moved = false;
        Throwable primaryFailure = null;
        try {
            try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 FileChannel out = privateStorages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                long declaredSize = in.size();
                if (declaredSize > maxBytes) {
                    throw new IOException("Backup file exceeds maximum allowed size (" + declaredSize + " > " + maxBytes + "): " + source.getFileName());
                }
                ByteBuffer buffer = ByteBuffer.allocate(COPY_BUFFER_BYTES);
                long totalCopied = 0L;
                while (true) {
                    buffer.clear();
                    int read = in.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    if (read == 0) {
                        continue;
                    }
                    totalCopied += read;
                    if (totalCopied > maxBytes) {
                        throw new IOException("Backup file exceeds maximum allowed size (" + totalCopied + " > " + maxBytes + "): " + source.getFileName());
                    }
                    buffer.flip();
                    while (buffer.hasRemaining()) {
                        if (out.write(buffer) <= 0) {
                            throw new IOException("Restore file channel write made no progress");
                        }
                    }
                }
                out.force(true);
            }
            privateStorages.requireOwnerOnlyFile(tmp);
            atomicMove(tmp, normalizedDest);
            moved = true;
        } catch (IOException | RuntimeException | Error ex) {
            primaryFailure = ex;
            throw ex;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanupEx) {
                    primaryFailure.addSuppressed(cleanupEx);
                    LOG.debug("Best-effort rollback temp cleanup failed for '{}'", tmp.getFileName(), cleanupEx);
                }
            }
        }
    }

    private static long maxRestoreBytes(Path source) {
        String name = source.getFileName() != null ? source.getFileName().toString() : "";
        return name.contains(".jar") ? MAX_JAR_RESTORE_BYTES : MAX_RESTORE_BYTES;
    }

    private static void writeAll(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            if (channel.write(buf) <= 0) {
                throw new IOException("File channel write made no progress");
            }
        }
    }

    private static String randomHex16() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String decodeUtf8Strict(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new IOException("Pending environment-change marker is not valid UTF-8", ex);
        }
    }

    private record PendingState(Path target, Path backup, int attempts) {
    }
}
