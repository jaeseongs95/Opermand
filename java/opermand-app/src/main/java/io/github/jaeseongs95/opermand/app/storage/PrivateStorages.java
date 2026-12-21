package io.github.jaeseongs95.opermand.app.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;


/**
 * Picks the {@link PrivateStorage} rule that the file store of a path supports and applies it; the strategy beans are injected as a {@code List}, so a rule for another
 * kind of file store is a new bean and no change here. The rules are tried in the list order supplied to the constructor (explicitly wired as POSIX before ACL in
 * {@link PrivateStorageConfiguration}). A file store that no rule supports is refused with {@link UnsafeStorageException}: a path is never created with wide rights
 * because the store cannot narrow them.
 *
 * <p>Shared single implementation used by both {@code opermand-store} and {@code opermand-ssh}.
 */
public class PrivateStorages {

    private static final Set<String> UNPROTECTED_REMOVABLE_FS_TYPES = Set.of("fat", "fat16", "fat32", "vfat", "exfat", "msdos");

    /** Resolves the backing {@link FileStore} for an existing path (abstraction for testing non-POSIX/non-ACL stores such as FAT/exFAT). */
    @FunctionalInterface
    public interface FileStoreResolver {

        FileStore resolve(Path existingPath) throws IOException;
    }

    /** Result of inspecting whether a path's backing file store can isolate owner-only storage. */
    public sealed interface StoreCapability permits StoreCapability.Supported, StoreCapability.Unsupported {

        record Supported(String storeType, PrivateStorage rule) implements StoreCapability {
        }

        record Unsupported(String storeType, boolean removableFatFamily, String reason) implements StoreCapability {
        }
    }

    private final List<PrivateStorage> rules;
    private final FileStoreResolver storeResolver;

    public PrivateStorages(List<PrivateStorage> rules) {
        this(rules, Files::getFileStore);
    }

    public PrivateStorages(List<PrivateStorage> rules, FileStoreResolver storeResolver) {
        this.rules = List.copyOf(rules);
        this.storeResolver = Objects.requireNonNull(storeResolver, "storeResolver");
    }

    static Deque<Path> missingDirectories(Path folder) {
        Deque<Path> missing = new ArrayDeque<>();
        for (Path path = folder.toAbsolutePath().normalize(); path != null && !Files.exists(path, LinkOption.NOFOLLOW_LINKS); path = path.getParent()) {
            missing.push(path);
        }
        return missing;
    }

    /** Creates the folder private to its owner; an existing folder is left as it is. */
    public void createFolder(Path folder) throws IOException {
        ruleFor(folder).createFolder(folder);
    }

    /** Opens the file; a file that this call creates is private to its owner. */
    public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
        return ruleFor(file).open(file, options);
    }

    /**
     * Creates the missing parent folders and an empty file, private to its owner; existing folders and files are left as they are (including when a folder stands at
     * {@code file}, which the caller judges).
     */
    public void createPrivateFile(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        Path absolute = file.toAbsolutePath();
        PrivateStorage rule = ruleFor(absolute);
        Path folder = absolute.getParent();
        if (folder != null) {
            rule.createFolder(folder);
        }
        try {
            rule.open(absolute, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)).close();
        } catch (FileAlreadyExistsException | AccessDeniedException notCreated) {
            if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            throw notCreated;
        }
    }

    /** The path must be a folder (or a link to one). Its rights and its owner are not looked at. */
    public void requireFolder(Path folder) {
        if (!Files.isDirectory(folder)) {
            throw new UnsafeStorageException(folder.toString(), "not a folder");
        }
    }

    /** The path must be a regular file (or a link to one); a folder, a device or a link whose target is missing is refused. Its rights and its owner are not looked at. */
    public void requireRegularFile(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new UnsafeStorageException(file.toString(), "not a regular file");
        }
    }

    /**
     * Verifies that an existing private key file is a regular file on a permission-enforcing file store and restricted to its owner only.
     */
    public void requireOwnerOnlyFile(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        requireRegularFile(file);
        ruleFor(file).verifyOwnerOnly(file);
    }

    /**
     * Verifies that an existing private directory is not a symlink, sits on a permission-enforcing file store,
     * and is restricted to its owner only.
     */
    public void requireOwnerOnlyDirectory(Path directory) throws IOException {
        Objects.requireNonNull(directory, "directory");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(directory.toString(), "not a directory");
        }
        ruleFor(directory).verifyOwnerOnlyDirectory(directory);
    }

    /** Inspects the file store backing {@code path} and returns an explicit capability diagnostic. */
    public StoreCapability inspectStore(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        FileStore store = storeResolver.resolve(nearestExisting(path));
        String storeType = store.type() != null ? store.type() : "unknown";
        for (PrivateStorage rule : rules) {
            if (rule.supports(store)) {
                return new StoreCapability.Supported(storeType, rule);
            }
        }
        String normalizedType = storeType.toLowerCase(Locale.ROOT);
        boolean fatFamily = UNPROTECTED_REMOVABLE_FS_TYPES.contains(normalizedType);
        String reason = fatFamily
            ? "the file store " + store + " (" + storeType + ") uses a FAT/exFAT filesystem that supports neither permission bits (posix) nor an access control list (acl); move private data to an NTFS, ext4, XFS, or APFS volume"
            : "the file store " + store + " supports neither permission bits (posix) nor an access control list (acl), so a path cannot be made private to its owner";
        return new StoreCapability.Unsupported(storeType, fatFamily, reason);
    }

    /** The rule of the file store that holds the path, or of the nearest folder above it that exists. */
    public PrivateStorage ruleFor(Path path) throws IOException {
        return switch (inspectStore(path)) {
            case StoreCapability.Supported supported -> supported.rule();
            case StoreCapability.Unsupported unsupported -> throw new UnsafeStorageException(path.toString(), unsupported.reason());
        };
    }

    /**
     * The path itself, or the nearest folder above it, that exists <em>and can be asked for its file store</em>. A link whose target is missing counts as not existing: the file
     * store of a path is that of its target, so asking it for the file store of such a link fails with {@code NoSuchFileException} and the caller would get that, not the answer
     * "not a regular file" it can give for the link.
     */
    private Path nearestExisting(Path path) {
        Path existing = path.toAbsolutePath();
        while (existing.getParent() != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        return existing;
    }
}
