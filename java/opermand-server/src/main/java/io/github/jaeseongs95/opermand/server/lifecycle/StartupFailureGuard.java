package io.github.jaeseongs95.opermand.server.lifecycle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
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
    private static final int MAX_RESTORE_BYTES = 2 * 1024 * 1024;

    private final Path markerPath;
    private final PrivateStorages privateStorages = PrivateFileVault.defaultStorages();

    public StartupFailureGuard(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        this.markerPath = dataDir.toAbsolutePath().normalize().resolve(PENDING_FILE_NAME);
    }

    public Path markerPath() {
        return markerPath;
    }

    /** Returns {@code true} if a pending environment-change marker currently exists. */
    public boolean hasPending() {
        return Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS);
    }

    /** Writes a fresh pending marker ({@code attempts=0}) atomically before restarting after an environment change. */
    public void writePending(Path targetFile, Path backupFile) {
        Objects.requireNonNull(targetFile, "targetFile");
        Objects.requireNonNull(backupFile, "backupFile");
        Path normalizedTarget = targetFile.toAbsolutePath().normalize();
        Path normalizedBackup = backupFile.toAbsolutePath().normalize();
        try {
            PrivateFileVault.requireNoLinkOrReparseInChain(normalizedTarget);
            PrivateFileVault.requireNoLinkOrReparseInChain(normalizedBackup);
        } catch (IOException | UnsafeStorageException ex) {
            IOException io = ex instanceof IOException ioEx ? ioEx : new IOException(ex.getMessage(), ex);
            throw new UncheckedIOException("Refusing symbolic link or NTFS junction in pending marker paths", io);
        }
        writeMarker(normalizedTarget, normalizedBackup, 0);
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
            } catch (IOException | UnsafeStorageException ex) {
                LOG.error("Failed to restore environment backup '{}'; exiting with code {}", state.backup(), ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS, ex);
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
            if (Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    PendingState state = readMarker();
                    String fileName = state.target().getFileName() != null ? state.target().getFileName().toString() : "";
                    if (fileName.endsWith(".jar")) {
                        PortalReleaseUpdater.pruneOldBackups(state.target().getParent(), fileName, 2, state.backup());
                    }
                } catch (IOException | RuntimeException ex) {
                    LOG.debug("Skipping JAR backup pruning while clearing pending marker '{}': {}", markerPath, ex.getMessage());
                }
            }
            if (Files.deleteIfExists(markerPath)) {
                LOG.info("Cleared pending environment-change marker '{}' after healthy startup", markerPath);
            }
        } catch (IOException | UnsafeStorageException ex) {
            LOG.warn("Could not delete pending environment-change marker '{}': {}", markerPath, ex.getMessage());
        }
    }

    private PendingState readMarker() throws IOException {
        PrivateFileVault vault = new PrivateFileVault(privateStorages);
        vault.requireRegularNonLink(markerPath);
        byte[] raw = vault.readBoundedRegularFile(markerPath, MAX_MARKER_BYTES);
        List<String> lines = List.of(new String(raw, StandardCharsets.UTF_8).split("\\R"));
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
        return new PendingState(Path.of(target), Path.of(backup), attempts);
    }

    private void writeMarker(Path target, Path backup, int attempts) {
        String content = "target=" + target + "\nbackup=" + backup + "\nattempts=" + attempts + "\n";
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            Path parent = markerPath.getParent();
            if (parent != null) {
                vault.requireDirectoryNonLink(parent);
                privateStorages.createFolder(parent);
            }
            PrivateFileVault.requireNoLinkOrReparseInChain(markerPath);
            if (Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS)) {
                vault.requireRegularNonLink(markerPath);
            }
            Path tmp = markerPath.resolveSibling(PENDING_FILE_NAME + ".tmp-" + randomHex16());
            try (FileChannel ch = privateStorages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                writeAll(ch, content.getBytes(StandardCharsets.UTF_8));
                ch.force(true);
            }
            try {
                atomicMove(tmp, markerPath);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | UnsafeStorageException ex) {
            IOException io = ex instanceof IOException ioEx ? ioEx : new IOException(ex.getMessage(), ex);
            throw new UncheckedIOException("Failed to write pending environment-change marker: " + markerPath, io);
        }
    }

    private void atomicCopy(Path source, Path destination) throws IOException {
        PrivateFileVault vault = new PrivateFileVault(privateStorages);
        vault.requireRegularNonLink(source);
        Path normalizedDest = destination.toAbsolutePath().normalize();
        Path parent = normalizedDest.getParent();
        if (parent != null) {
            vault.requireDirectoryNonLink(parent);
            privateStorages.createFolder(parent);
        }
        PrivateFileVault.requireNoLinkOrReparseInChain(normalizedDest);
        if (Files.exists(normalizedDest, LinkOption.NOFOLLOW_LINKS)) {
            vault.requireRegularNonLink(normalizedDest);
        }
        Path tmp = normalizedDest.resolveSibling(normalizedDest.getFileName() + ".rollback.tmp-" + randomHex16());
        byte[] backupBytes = readBoundedUnboundedIfJar(vault, source);
        try (FileChannel ch = privateStorages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeAll(ch, backupBytes);
            ch.force(true);
        }
        try {
            atomicMove(tmp, normalizedDest);
            privateStorages.requireOwnerOnlyFile(normalizedDest);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] readBoundedUnboundedIfJar(PrivateFileVault vault, Path source) throws IOException {
        String name = source.getFileName() != null ? source.getFileName().toString() : "";
        int limit = name.contains(".jar") ? 256 * 1024 * 1024 : MAX_RESTORE_BYTES;
        return vault.readBoundedRegularFile(source, limit);
    }

    private static void writeAll(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static String randomHex16() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record PendingState(Path target, Path backup, int attempts) {
    }
}
