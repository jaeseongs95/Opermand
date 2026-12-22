package io.github.jaeseongs95.opermand.migrate.settings;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Creates a file that only its owner can use via the shared {@code PrivateStorages} and {@link PrivateFileVault} security rules.
 *
 * <p>The content is written to a fresh {@code CREATE_NEW} staging file in the same folder, {@code force(true)}d, and moved into
 * place without {@code ATOMIC_MOVE} and without overwriting an existing path ({@link FileAlreadyExistsException}, checked with
 * {@link LinkOption#NOFOLLOW_LINKS} and NTFS reparse-point rejection). Any newly created staging file or empty parent folders are cleaned up on failure.
 */
public final class OwnerOnlyFile {

    private static final Logger LOG = LoggerFactory.getLogger(OwnerOnlyFile.class);

    private final SecureRandom random = new SecureRandom();
    private final PrivateFileVault vault = PrivateFileVault.defaultVault();

    /**
     * Creates the file with the content, private to its owner.
     *
     * @throws FileAlreadyExistsException when something is already at the path (including a broken symbolic link; it is left as it is)
     * @throws IOException when the file cannot be made private or written; nothing newly created is left behind
     */
    public void createNew(Path file, byte[] content) throws IOException {
        vault.requireLocalPathIo(file);
        Path rawAbsolute = file.toAbsolutePath();
        vault.requireLocalPathIo(rawAbsolute);
        Path rawParent = rawAbsolute.getParent();
        if (rawParent != null) {
            vault.validateNoLinkOrReparseInChainIo(rawParent);
        }
        Path absolute = rawAbsolute.normalize();
        vault.requireLocalPathIo(absolute);
        Path normalizedParent = absolute.getParent();
        if (normalizedParent != null) {
            vault.validateNoLinkOrReparseInChainIo(normalizedParent);
            vault.requireDirectoryNonLinkIo(normalizedParent);
        }
        if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(absolute.toString());
        }
        Path folder = absolute.getParent();
        List<Path> createdFolders = createPrivateFolders(folder);
        Path staging = null;
        try {
            if (folder != null) {
                vault.requireDirectoryNonLinkIo(folder);
            }
            Path baseDir = folder == null ? Path.of(".").toAbsolutePath().normalize() : folder;
            staging = freshStagingPath(baseDir);
            try (FileChannel channel = vault.openPrivateIo(staging, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer rest = ByteBuffer.wrap(content);
                while (rest.hasRemaining()) {
                    if (channel.write(rest) <= 0) {
                        throw new IOException("File channel write made no progress");
                    }
                }
                channel.force(true);
            }
            if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(absolute.toString());
            }
            Path source = staging;
            vault.moveWithTransientRetry(() -> Files.move(source, absolute));
        } catch (IOException | RuntimeException | Error e) {
            if (staging != null) {
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException ex) {
                    e.addSuppressed(ex);
                    LOG.debug("Best-effort cleanup failed for staging file {}", staging, ex);
                }
            }
            rollbackFolders(createdFolders, e);
            throw e;
        }
    }

    private List<Path> createPrivateFolders(Path folder) throws IOException {
        if (folder == null || Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        Deque<Path> missing = new ArrayDeque<>();
        Path cursor = folder;
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(cursor);
            cursor = cursor.getParent();
        }
        if (cursor != null) {
            vault.requireDirectoryNonLinkIo(cursor);
        }
        List<Path> created = new ArrayList<>();
        try {
            for (Path dir : missing) {
                vault.createPrivateFolderIo(dir);
                created.add(dir);
            }
            return created;
        } catch (IOException | RuntimeException | Error e) {
            rollbackFolders(created, e);
            throw e;
        }
    }

    private static void rollbackFolders(List<Path> created, Throwable primary) {
        for (int i = created.size() - 1; i >= 0; i--) {
            try {
                Files.deleteIfExists(created.get(i));
            } catch (IOException ex) {
                primary.addSuppressed(ex);
                LOG.debug("Best-effort rollback failed for newly created folder", ex);
            }
        }
    }

    private Path freshStagingPath(Path folder) {
        byte[] suffix = new byte[8];
        random.nextBytes(suffix);
        return folder.resolve(".opermand-migrate-" + HexFormat.of().formatHex(suffix) + ".tmp");
    }
}
