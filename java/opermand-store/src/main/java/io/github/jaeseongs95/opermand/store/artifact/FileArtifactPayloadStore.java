package io.github.jaeseongs95.opermand.store.artifact;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.storage.PayloadWrite;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.store.attachment.CorruptedEncryptedPayloadException;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * {@link ArtifactPayloadStore} over one folder, {@code StorageRoots#artifacts()}: the bytes of an artifact are stored encrypted at rest as {@code <id>.part} using
 * {@link ChunkedAeadCodec} ({@code PAE1}, 16 KiB fixed chunks with AES-256-GCM). Every method does file I/O, so it is called outside a transaction (Principles 4.4).
 *
 * <p>What is created is private to its owner ({@link PrivateStorages}); what exists is used as it is (decision). An append acquires a file lock, verifies the
 * logical plaintext offset, re-encrypts any trailing partial chunk with a fresh random IV, and calls {@code FileChannel#force(true)} before returning.
 */
@Component
public class FileArtifactPayloadStore implements ArtifactPayloadStore, RetainedPayloads {

    /** Opaque 48-hex filename with no extension so file kind/purpose is not exposed on disk. */
    private static final Pattern STORED_NAME = Pattern.compile("[a-f0-9]{48}");
    private static final Pattern QUARANTINED_NAME = Pattern.compile("[a-f0-9]{48}(?:-[1-9][0-9]*)?");
    private static final String QUARANTINE_FOLDER = "orphans";
    private static final SecureRandom DEFAULT_RANDOM = new SecureRandom();
    /**
     * Sentinel 1-byte lock offset past any real file content so writer serialization conflicts with other writers and full-file external locks
     * without triggering Windows mandatory-lock read failures on data bytes {@code [0..fileSize)}.
     */
    private static final long WRITE_LOCK_OFFSET = Long.MAX_VALUE - 1L;

    @FunctionalInterface
    interface FileMover {
        void move(Path source, Path target) throws IOException;
    }

    @FunctionalInterface
    interface ChannelOpener {
        FileChannel open(Path file, OpenOption... options) throws IOException;
    }

    private final Path root;
    private final PrivateFileVault vault;
    private final ChunkedAeadCodec codec;
    private final ChannelOpener channelOpener;

    @Autowired
    public FileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages, ChunkedAeadCodec codec) {
        this(roots, storages, codec, FileChannel::open);
    }

    /** Convenience constructor for unit tests without Spring: derives a keyring under {@code roots.keyring()}. */
    public FileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages) {
        this(roots, storages, defaultCodec(roots, storages));
    }

    FileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages, ChunkedAeadCodec codec, ChannelOpener channelOpener) {
        this.root = Objects.requireNonNull(roots, "roots").artifacts();
        this.vault = new PrivateFileVault(Objects.requireNonNull(storages, "storages"));
        this.codec = Objects.requireNonNull(codec, "codec");
        this.channelOpener = Objects.requireNonNull(channelOpener, "channelOpener");
    }

    FileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages, ChunkedAeadCodec codec, FileMover mover, LongConsumer retryWait) {
        this.root = Objects.requireNonNull(roots, "roots").artifacts();
        Objects.requireNonNull(mover, "mover");
        Objects.requireNonNull(retryWait, "retryWait");
        this.vault = new PrivateFileVault(Objects.requireNonNull(storages, "storages"), (src, dst, opts) -> mover.move(src, dst), dir -> { }, retryWait);
        this.codec = Objects.requireNonNull(codec, "codec");
        this.channelOpener = FileChannel::open;
    }

    private static ChunkedAeadCodec defaultCodec(StorageRoots roots, PrivateStorages storages) {
        AttachmentKeyring keyring = new AttachmentKeyring(roots.keyring().resolve(AttachmentKeyring.DEFAULT_FILE_NAME), storages, DEFAULT_RANDOM, Clock.systemUTC());
        return new ChunkedAeadCodec(keyring, DEFAULT_RANDOM);
    }

    @Override
    public PayloadWrite append(ArtifactId id, long offset, byte[] data) {
        if (data.length < 1 || data.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        }
        if (offset < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        }
        Path folder = preparedRoot();
        Path file = fileOf(folder, id);
        try {
            boolean exists = vault.exists(file);
            if (exists) {
                vault.requireRegularNonLink(file);
            } else if (offset != 0) {
                // A file is created by its first chunk only; creating it for a later one would leave an empty file behind a refusal.
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
            }
            try (FileChannel channel = openForWrite(file, !exists); FileLock lock = channel.tryLock(WRITE_LOCK_OFFSET, 1L, false)) {
                if (lock == null) {
                    throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY);
                }
                long currentPlain = codec.plaintextLength(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value());
                if (currentPlain != offset) {
                    throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
                }
                long updatedPlain = codec.append(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value(), offset, data);
                return new PayloadWrite(updatedPlain);
            }
        } catch (OverlappingFileLockException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY, e);
        } catch (FileAlreadyExistsException e) {
            // Two first chunks of the same artifact arrive together: both saw no file, one created it, and this one lost the creation.
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY, e);
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (CorruptedEncryptedPayloadException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    @Override
    public void truncate(ArtifactId id, long length) {
        if (length < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        }
        Path file = existingFile(id);
        try (FileChannel channel = channelOpener.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock lock = channel.tryLock(WRITE_LOCK_OFFSET, 1L, false)) {
            if (lock == null) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY);
            }
            long currentPlain = codec.plaintextLength(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value());
            if (length > currentPlain) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
            }
            codec.truncate(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value(), length);
        } catch (OverlappingFileLockException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY, e);
        } catch (CorruptedEncryptedPayloadException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        } catch (IOException e) {
            throw readFailure(file, e);
        }
    }

    @Override
    public long length(ArtifactId id) {
        Path file = existingFile(id);
        try (FileChannel channel = channelOpener.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return codec.plaintextLength(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value());
        } catch (CorruptedEncryptedPayloadException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        } catch (IOException e) {
            throw readFailure(file, e);
        }
    }

    @Override
    public PayloadRead open(ArtifactId id) {
        Path file = existingFile(id);
        try {
            FileChannel channel = channelOpener.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            ChunkedAeadCodec.DecryptedStream stream = codec.openDecryptingChannel(channel, ChunkedAeadCodec.Scope.ARTIFACT, id.value());
            return new PayloadRead(stream.channel(), stream.plaintextLength());
        } catch (CorruptedEncryptedPayloadException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        } catch (IOException e) {
            throw readFailure(file, e);
        }
    }

    /** Deletes the file; a file that is not there is already deleted. A symbolic link is removed as a link, its target is not touched; one name of a hard-linked file is removed. */
    @Override
    public void delete(ArtifactId id) {
        Path file = fileOf(preparedRoot(), id);
        try {
            vault.deleteIfExists(file);
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    /**
     * Moves the file to {@code orphans/} next to the payloads and keeps every byte; nothing in the store deletes that folder's files. Never uses {@code ATOMIC_MOVE}
     * instead retries on {@code FileAlreadyExistsException} with the next free suffix.
     */
    @Override
    public void quarantine(ArtifactId id) {
        Path folder = preparedRoot();
        Path file = fileOf(folder, id);
        try {
            Path safeFile = PrivateFileVault.validateNoLinkOrReparseInChain(file);
            if (!vault.exists(safeFile)) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
            }
            vault.requireRegularNonLink(safeFile);
            vault.quarantineUnique(safeFile, folder.resolve(QUARANTINE_FOLDER), id.value());
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    @Override
    public Set<ArtifactId> stored() {
        Path folder = preparedRoot();
        Set<ArtifactId> found = new HashSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (STORED_NAME.matcher(name).matches()) {
                    vault.requireRegularNonLink(entry);
                    found.add(new ArtifactId(name));
                }
            }
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
        return Set.copyOf(found);
    }

    /** The number and the logical sizes of the regular files in {@code orphans/}; links and NTFS junctions are refused, a missing folder is zero. */
    @Override
    public Held held() {
        Path quarantine = root.resolve(QUARANTINE_FOLDER);
        Path safeQuarantine;
        try {
            safeQuarantine = PrivateFileVault.validateNoLinkOrReparseInChain(quarantine);
            if (!Files.exists(safeQuarantine, LinkOption.NOFOLLOW_LINKS)) {
                return new Held(0L, 0L);
            }
            BasicFileAttributes dirAttrs = PrivateFileVault.requireNotLinkOrReparse(safeQuarantine);
            if (!dirAttrs.isDirectory()) {
                return new Held(0L, 0L);
            }
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
        long files = 0L;
        long total = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(safeQuarantine)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!QUARANTINED_NAME.matcher(name).matches()) {
                    continue;
                }
                BasicFileAttributes attributes = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isRegularFile() && !attributes.isSymbolicLink() && !attributes.isOther()) {
                    files++;
                    String idPart = name.substring(0, 48);
                    total += codec.plaintextLengthOrRawSize(entry, ChunkedAeadCodec.Scope.ARTIFACT, idPart);
                }
            }
        } catch (IOException e) {
            throw ioFailure(e);
        }
        return new Held(files, total);
    }

    @Override
    public DiskSpace usable() {
        try {
            return new DiskSpace(vault.usableBytes(root));
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    /** Raw size on disk of an existing payload file; used by startup corruption classification when a file is shorter than a valid PAE1 header. */
    long rawFileSize(ArtifactId id) {
        Path file = existingFile(id);
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new UnsafeStorageException(file.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
            }
            if (!attrs.isRegularFile()) {
                throw new UnsafeStorageException(file.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file");
            }
            return attrs.size();
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    private Path preparedRoot() {
        try {
            return vault.ensureDirectory(root);
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
    }

    private Path existingFile(ArtifactId id) {
        Path file = fileOf(preparedRoot(), id);
        if (!vault.exists(file)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        }
        try {
            vault.requireRegularNonLink(file);
        } catch (UnsafeStorageException e) {
            throw unsafe(e);
        } catch (IOException e) {
            throw ioFailure(e);
        }
        return file;
    }

    private Path fileOf(Path folder, ArtifactId id) {
        return folder.resolve(id.value());
    }

    private FileChannel openForWrite(Path file, boolean create) throws IOException {
        Set<OpenOption> options = create
            ? Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)
            : Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        return vault.openChannel(file, options);
    }

    private RequestRefusedException readFailure(Path file, IOException cause) {
        if (isDataRegionLocked(file)) {
            return new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY, cause);
        }
        return ioFailure(cause);
    }

    private boolean isDataRegionLocked(Path file) {
        try (FileChannel probe = channelOpener.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             FileLock shared = probe.tryLock(0L, 1L, true)) {
            return shared == null;
        } catch (OverlappingFileLockException e) {
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private RequestRefusedException unsafe(UnsafeStorageException cause) {
        return new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE, cause);
    }

    private RequestRefusedException ioFailure(IOException cause) {
        return new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, cause);
    }
}
