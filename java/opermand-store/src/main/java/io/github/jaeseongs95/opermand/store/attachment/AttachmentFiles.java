package io.github.jaeseongs95.opermand.store.attachment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Disk layout and owner-only file operations for encrypted operation-body attachments (stage 4 design B-15).
 *
 * <p>Files live at {@code <attachments>/<id[0..2]>/<id>} with zero path metadata in the database. Writes go to a temporary file in the same bucket created private to
 * the owner via {@link PrivateStorages}, are {@code force(true)}d, and are moved into place with {@code REPLACE_EXISTING} (never {@code ATOMIC_MOVE}).
 */
@Component
public class AttachmentFiles {

    private static final Logger LOG = LoggerFactory.getLogger(AttachmentFiles.class);
    private static final String QUARANTINE_FOLDER = "quarantine";
    private static final Pattern BUCKET_NAME = Pattern.compile("[a-f0-9]{2}");
    private static final Pattern ID_NAME = Pattern.compile("[a-f0-9]{48}");
    static final int MAX_ATTACHMENT_BLOB_BYTES = 128 * 1024 * 1024;

    private final StorageRoots roots;
    private final PrivateFileVault vault;
    private final SecureRandom random;

    public AttachmentFiles(StorageRoots roots, PrivateStorages storages, SecureRandom random) {
        this.roots = Objects.requireNonNull(roots, "roots");
        this.vault = new PrivateFileVault(Objects.requireNonNull(storages, "storages"));
        this.random = Objects.requireNonNull(random, "random");
    }

    /** Path of the encrypted blob derived exclusively from {@code id}. */
    public Path pathOf(AttachmentId id) {
        Objects.requireNonNull(id, "id");
        return roots.attachments().resolve(id.bucket()).resolve(id.value());
    }

    /** Path where an orphaned blob is quarantined. */
    public Path quarantinePathOf(AttachmentId id) {
        Objects.requireNonNull(id, "id");
        return roots.attachments().resolve(QUARANTINE_FOLDER).resolve(id.value());
    }

    /** Writes {@code ciphertext} to a private temp file, calls {@code force(true)}, and moves it into place without {@code ATOMIC_MOVE}. */
    public void write(AttachmentId id, byte[] ciphertext) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ciphertext, "ciphertext");
        Path root = roots.attachments();
        Path bucket = root.resolve(id.bucket());
        Path target = bucket.resolve(id.value());
        try {
            vault.ensureDirectory(root);
            vault.writePrivateTempAndReplace(bucket, id.value(), target, ciphertext, random);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write attachment file " + id.value(), e);
        }
    }

    /** Reads all bytes of the attachment blob with non-link verification and bounded channel read; missing file raises {@link AttachmentUnreadableException.Reason#MISSING_FILE}. */
    public byte[] read(AttachmentId id, AttachmentRole role) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(role, "role");
        Path file = pathOf(id);
        Path bucket = file.getParent();
        try {
            if (bucket != null) {
                vault.requireDirectoryNonLink(bucket);
            }
            Path safeFile = PrivateFileVault.validateNoLinkOrReparseInChain(file);
            if (!Files.exists(safeFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new AttachmentUnreadableException(id, role, AttachmentUnreadableException.Reason.MISSING_FILE,
                    "Attachment file is missing: " + id.value());
            }
            vault.requireRegularNonLink(safeFile);
            return vault.readBoundedRegularFile(safeFile, MAX_ATTACHMENT_BLOB_BYTES);
        } catch (NoSuchFileException e) {
            throw new AttachmentUnreadableException(id, role, AttachmentUnreadableException.Reason.MISSING_FILE,
                "Attachment file is missing: " + id.value(), e);
        } catch (UnsafeStorageException | IOException e) {
            throw new AttachmentUnreadableException(id, role, AttachmentUnreadableException.Reason.IO_ERROR,
                "Attachment file could not be read: " + id.value(), e);
        }
    }

    /** Best-effort deletion for an uncommitted prepared attachment file after a DB rollback. */
    public void deleteIfExists(AttachmentId id) {
        Objects.requireNonNull(id, "id");
        try {
            vault.deleteIfExists(pathOf(id));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to discard prepared attachment " + id.value(), e);
        }
    }

    /** Scans valid bucket folders for attachment files whose last-modified time is at or before {@code cutoff}, rejecting linked roots/ancestors. */
    public Set<AttachmentId> storedFilesOlderThan(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        Path root = roots.attachments();
        Path safeRoot;
        try {
            safeRoot = PrivateFileVault.validateNoLinkOrReparseInChain(root);
            if (!Files.exists(safeRoot, LinkOption.NOFOLLOW_LINKS)) {
                return Set.of();
            }
            BasicFileAttributes rootAttrs = PrivateFileVault.requireNotLinkOrReparse(safeRoot);
            if (!rootAttrs.isDirectory()) {
                return Set.of();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to inspect attachment directory " + root, e);
        }
        Set<AttachmentId> found = new HashSet<>();
        try (Stream<Path> buckets = Files.list(safeRoot)) {
            for (Path bucket : buckets.toList()) {
                Path bucketName = bucket.getFileName();
                if (bucketName == null || !BUCKET_NAME.matcher(bucketName.toString()).matches()) {
                    continue;
                }
                BasicFileAttributes bucketAttrs = Files.readAttributes(bucket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!bucketAttrs.isDirectory() || bucketAttrs.isSymbolicLink() || bucketAttrs.isOther()) {
                    continue;
                }
                try (Stream<Path> entries = Files.list(bucket)) {
                    for (Path entry : entries.toList()) {
                        Path entryName = entry.getFileName();
                        if (entryName == null || !ID_NAME.matcher(entryName.toString()).matches()) {
                            continue;
                        }
                        BasicFileAttributes entryAttrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!entryAttrs.isRegularFile() || entryAttrs.isSymbolicLink() || entryAttrs.isOther()) {
                            continue;
                        }
                        Instant modified = entryAttrs.lastModifiedTime().toInstant();
                        if (!modified.isAfter(cutoff)) {
                            found.add(new AttachmentId(entryName.toString()));
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan attachment directory " + root, e);
        }
        return Set.copyOf(found);
    }

    /** Moves an orphaned file into {@code <attachments>/quarantine/<id>} without permanent deletion. */
    public void quarantine(AttachmentId id) {
        Objects.requireNonNull(id, "id");
        Path source = pathOf(id);
        Path quarantineDir = roots.attachments().resolve(QUARANTINE_FOLDER);
        try {
            Path safeSource = PrivateFileVault.validateNoLinkOrReparseInChain(source);
            if (!Files.exists(safeSource, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            vault.requireRegularNonLink(safeSource);
            vault.quarantineUnique(safeSource, quarantineDir, id.value());
        } catch (NoSuchFileException ex) {
            LOG.debug("Orphan attachment {} already absent before quarantine move", id.value(), ex);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to quarantine orphan attachment " + id.value(), e);
        }
    }
}
