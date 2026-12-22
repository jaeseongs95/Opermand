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
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;


/**
 * {@link PrivateStorage} for a file store with the {@code posix} view: a folder that this rule creates is {@code rwx------} (its missing parents too, each one is created with
 * the attribute), a file {@code rw-------}. The process umask can only narrow these modes. Right after creating a folder or file, the rule reads back its permissions and
 * removes what this call created if group/others have any access. Existing paths are neither read nor changed (decision).
 */
public final class PosixPrivateStorage implements PrivateStorage {

    private static final String POSIX_VIEW = "posix";
    private static final String UNIX_UID_ATTR = "unix:uid";
    private static final Path PROC_SELF = Path.of("/proc/self");
    private static final Set<PosixFilePermission> GROUP_AND_OTHERS = Set.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
    private static final FileAttribute<Set<PosixFilePermission>> FOLDER_MODE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    private static final FileAttribute<Set<PosixFilePermission>> FILE_MODE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    /** How the rule reads the permissions of the path it has just created or verified. */
    @FunctionalInterface
    public interface PermissionReader {

        Set<PosixFilePermission> permissionsOf(Path path) throws IOException;
    }

    /** Reads the POSIX UID of a path (abstraction for testing UID mismatch on any OS). */
    @FunctionalInterface
    public interface UidReader {

        Object uidOf(Path path) throws IOException;
    }

    /** Reads the owner principal name of a path when numeric UID attributes are unavailable. */
    @FunctionalInterface
    interface OwnerNameReader {

        String ownerOf(Path path) throws IOException;
    }

    private final PermissionReader reader;
    private final PermissionReader existingFileReader;
    private final UidReader uidReader;
    private final UidReader processUidReader;
    private final OwnerNameReader ownerNameReader;
    private final Supplier<String> processOwnerSupplier;

    /** The rule of the product: the permissions are what the file store reports. */
    public PosixPrivateStorage() {
        this(
            path -> Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS),
            path -> Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS),
            path -> Files.getAttribute(path, UNIX_UID_ATTR, LinkOption.NOFOLLOW_LINKS),
            PosixPrivateStorage::readCurrentProcessUid,
            PosixPrivateStorage::readFileOwnerName,
            PosixPrivateStorage::readCurrentProcessUser
        );
    }

    /**
     * A rule whose read-back is the given reader. Tests use it to stand in for a file store that ignores modes
     * or to exercise POSIX private-key verification cleanly on non-POSIX hosts.
     */
    public PosixPrivateStorage(PermissionReader reader) {
        this(reader, reader, path -> Files.getAttribute(path, UNIX_UID_ATTR, LinkOption.NOFOLLOW_LINKS),
            PosixPrivateStorage::readCurrentProcessUid, PosixPrivateStorage::readFileOwnerName, PosixPrivateStorage::readCurrentProcessUser);
    }

    public PosixPrivateStorage(PermissionReader reader, UidReader uidReader) {
        this(reader, reader, uidReader, PosixPrivateStorage::readCurrentProcessUid,
            PosixPrivateStorage::readFileOwnerName, PosixPrivateStorage::readCurrentProcessUser);
    }

    public PosixPrivateStorage(PermissionReader reader, UidReader uidReader, UidReader processUidReader) {
        this(reader, reader, uidReader, processUidReader,
            PosixPrivateStorage::readFileOwnerName, PosixPrivateStorage::readCurrentProcessUser);
    }

    PosixPrivateStorage(PermissionReader reader, UidReader uidReader, UidReader processUidReader,
                        OwnerNameReader ownerNameReader, Supplier<String> processOwnerSupplier) {
        this(reader, reader, uidReader, processUidReader, ownerNameReader, processOwnerSupplier);
    }

    private PosixPrivateStorage(PermissionReader reader, PermissionReader existingFileReader, UidReader uidReader,
                                UidReader processUidReader, OwnerNameReader ownerNameReader, Supplier<String> processOwnerSupplier) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.existingFileReader = Objects.requireNonNull(existingFileReader, "existingFileReader");
        this.uidReader = Objects.requireNonNull(uidReader, "uidReader");
        this.processUidReader = Objects.requireNonNull(processUidReader, "processUidReader");
        this.ownerNameReader = Objects.requireNonNull(ownerNameReader, "ownerNameReader");
        this.processOwnerSupplier = Objects.requireNonNull(processOwnerSupplier, "processOwnerSupplier");
    }

    @Override
    public boolean supports(FileStore store) {
        return store.supportsFileAttributeView(POSIX_VIEW);
    }

    @Override
    public void createFolder(Path folder) throws IOException {
        Deque<Path> missing = PrivateStorages.missingDirectories(folder);
        List<Path> created = new ArrayList<>();
        for (Path path : missing) {
            try {
                Files.createDirectory(path, FOLDER_MODE);
            } catch (FileAlreadyExistsException | AccessDeniedException notCreated) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                throw notCreated;
            }
            created.add(path);
            requireOwnerOnly(path, created.reversed());
        }
    }

    @Override
    public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
        if (options.contains(StandardOpenOption.CREATE)) {
            throw new IllegalArgumentException("A file is created with CREATE_NEW, so that the file system decides whether this call created it: " + options);
        }
        boolean created = options.contains(StandardOpenOption.CREATE_NEW);
        FileChannel channel = FileChannel.open(file, options, FILE_MODE);
        if (!created) {
            return channel;
        }
        try {
            requireOwnerOnly(file, List.of());
        } catch (UnsafeStorageException e) {
            try {
                channel.close();
            } catch (IOException closing) {
                e.addSuppressed(closing);
            }
            try {
                Files.deleteIfExists(file);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
                throw new UnsafeStorageException(
                    file.toString(),
                    e.getMessage() + "; [" + file + "] could not be removed again and is left with its wide rights",
                    e
                );
            }
            throw e;
        }
        return channel;
    }

    /** Enforces strict owner-only permissions (0600/0400: no group, other, or execute bits) and process-owner UID match on existing private key files. */
    @Override
    public void verifyOwnerOnly(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(file.toString(), "not a regular file");
        }
        Set<PosixFilePermission> permissions = existingFileReader.permissionsOf(file);
        if (!Collections.disjoint(permissions, GROUP_AND_OTHERS) || permissions.contains(PosixFilePermission.OWNER_EXECUTE)) {
            throw new UnsafeStorageException(file.toString(),
                "private file permissions " + PosixFilePermissions.toString(permissions) + " are not restricted to owner read/write (0600 or 0400)");
        }
        Path probeDir = file.getParent();
        if (probeDir == null) {
            probeDir = file.toAbsolutePath().getParent();
        }
        if (probeDir == null) {
            probeDir = file.toAbsolutePath();
        }
        verifyProcessOwnsPath(file, probeDir, "private file");
    }

    /** Enforces strict owner-only permissions (0700 or narrower, no group/other bits) and process-owner UID match on existing private directories. */
    @Override
    public void verifyOwnerOnlyDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(directory.toString(), "not a directory");
        }
        Set<PosixFilePermission> permissions = existingFileReader.permissionsOf(directory);
        if (!Collections.disjoint(permissions, GROUP_AND_OTHERS)) {
            throw new UnsafeStorageException(directory.toString(),
                "private directory permissions " + PosixFilePermissions.toString(permissions) + " are not restricted to owner only (0700)");
        }
        verifyProcessOwnsPath(directory, directory, "private directory");
    }

    private void verifyProcessOwnsPath(Path target, Path probeDir, String label) throws IOException {
        try {
            Object targetUid = uidReader.uidOf(target);
            Object procUid = processUidReader.uidOf(probeDir);
            if (targetUid == null || procUid == null) {
                verifyOwnerNameMatchesProcess(target, label);
                return;
            }
            if (!targetUid.equals(procUid)) {
                throw new UnsafeStorageException(target.toString(),
                    label + " owner uid " + targetUid + " does not match current process uid " + procUid);
            }
        } catch (UnsupportedOperationException ignored) {
            verifyOwnerNameMatchesProcess(target, label);
        }
    }

    private static Object readCurrentProcessUid(Path ignoredProbeDir) throws IOException {
        return Files.isDirectory(PROC_SELF) ? Files.getAttribute(PROC_SELF, UNIX_UID_ATTR) : null;
    }

    private static String readFileOwnerName(Path target) throws IOException {
        return Files.getOwner(target, LinkOption.NOFOLLOW_LINKS).getName();
    }

    private static String readCurrentProcessUser() {
        return ProcessHandle.current().info().user().orElse(null);
    }

    private void verifyOwnerNameMatchesProcess(Path target, String label) throws IOException {
        String procUser = processOwnerSupplier.get();
        if (procUser == null || procUser.isBlank()) {
            throw new UnsafeStorageException(target.toString(),
                "cannot determine current process user to verify " + label + " ownership");
        }
        String owner = ownerNameReader.ownerOf(target);
        if (owner == null || owner.isBlank()) {
            throw new UnsafeStorageException(target.toString(), label + " has no owner principal");
        }
        if (!ownerNameMatchesProcessUser(owner, procUser)) {
            throw new UnsafeStorageException(target.toString(),
                label + " owner " + owner + " does not match current process user " + procUser);
        }
    }

    /**
     * Compares a POSIX owner name against the current process user using case-sensitive exact matching.
     * Blank values and strings containing control, format, or invalid Unicode characters are rejected before comparison.
     */
    static boolean ownerNameMatchesProcessUser(String owner, String procUser) {
        if (owner == null || procUser == null
            || owner.isBlank() || procUser.isBlank()
            || Utf8Text.hasInvalidOrHiddenCharacters(owner)
            || Utf8Text.hasInvalidOrHiddenCharacters(procUser)) {
            return false;
        }
        return owner.equals(procUser);
    }

    private void requireOwnerOnly(Path created, List<Path> removeOnFailure) {
        String reason;
        Exception cause = null;
        try {
            Set<PosixFilePermission> permissions = reader.permissionsOf(created);
            if (Collections.disjoint(permissions, GROUP_AND_OTHERS)) {
                return;
            }
            reason = "the file store ignored the mode of the new path: its permissions are " + PosixFilePermissions.toString(permissions) + " and it cannot be made private to its owner";
        } catch (IOException | RuntimeException e) {
            reason = "the permissions of the new path could not be read back, so it cannot be shown to be private to its owner";
            cause = e;
        }
        List<Path> left = new ArrayList<>();
        List<IOException> failures = new ArrayList<>();
        for (Path path : removeOnFailure) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                failures.add(cleanup);
                left.add(path);
            }
        }
        if (!left.isEmpty()) {
            reason += "; " + left + " could not be removed again and is left with its wide rights (a later run uses an existing folder as it is, it does not look at its rights)";
        }
        UnsafeStorageException refusal = new UnsafeStorageException(created.toString(), reason, cause);
        failures.forEach(refusal::addSuppressed);
        throw refusal;
    }
}
