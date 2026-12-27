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
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;


/**
 * {@link PrivateStorage} for a file store with the {@code acl} view (an NTFS volume), where there are no permission bits.
 * Replaces the ACL of newly created folders/files with full control for the owner only (locale-independent, no hardcoded English account names —);
 * existing paths are neither read nor changed (decision).
 */
public final class AclPrivateStorage implements PrivateStorage {

    private static final String ACL_VIEW = "acl";

    /** Reads the {@link AclFileAttributeView} for an existing file (abstraction for testing ACL verification on any OS). */
    @FunctionalInterface
    public interface AclViewReader {

        AclFileAttributeView viewOf(Path path) throws IOException;
    }

    private final AclViewReader aclViewReader;
    private final Supplier<String> processOwnerSupplier;

    public AclPrivateStorage() {
        this(
            path -> Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS),
            () -> ProcessHandle.current().info().user().orElse(null)
        );
    }

    public AclPrivateStorage(AclViewReader aclViewReader) {
        this(aclViewReader, () -> ProcessHandle.current().info().user().orElse(null));
    }

    public AclPrivateStorage(AclViewReader aclViewReader, Supplier<String> processOwnerSupplier) {
        this.aclViewReader = Objects.requireNonNull(aclViewReader, "aclViewReader");
        this.processOwnerSupplier = Objects.requireNonNull(processOwnerSupplier, "processOwnerSupplier");
    }

    @Override
    public boolean supports(FileStore store) {
        return store.supportsFileAttributeView(ACL_VIEW);
    }

    @Override
    public void createFolder(Path folder) throws IOException {
        Deque<Path> missing = PrivateStorages.missingDirectories(folder);
        List<Path> created = new ArrayList<>();
        for (Path path : missing) {
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException | AccessDeniedException notCreated) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                throw notCreated;
            }
            created.add(path);
            try {
                protect(path, true);
            } catch (IOException | RuntimeException e) {
                throw refusal(path, e, removeAll(created.reversed(), e));
            }
        }
    }

    @Override
    public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
        if (options.contains(StandardOpenOption.CREATE)) {
            throw new IllegalArgumentException("A file is created with CREATE_NEW, so that the file system decides whether this call created it: " + options);
        }
        boolean created = options.contains(StandardOpenOption.CREATE_NEW);
        FileChannel channel = FileChannel.open(file, options);
        if (!created) {
            return channel;
        }
        try {
            protect(file, false);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closing) {
                e.addSuppressed(closing);
            }
            throw refusal(file, e, removeAll(List.of(file), e));
        }
        return channel;
    }

    /** Enforces strict owner-only ACLs and process-owner match on existing private key files. */
    @Override
    public void verifyOwnerOnly(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(file.toString(), "not a regular file");
        }
        verifyOwnerOnlyAclEntries(file, "private file");
    }

    /** Enforces strict owner-only ACLs and process-owner match on existing private directories. */
    @Override
    public void verifyOwnerOnlyDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(directory.toString(), "not a directory");
        }
        verifyOwnerOnlyAclEntries(directory, "private directory");
    }

    private void verifyOwnerOnlyAclEntries(Path target, String label) throws IOException {
        AclFileAttributeView aclView = aclViewReader.viewOf(target);
        if (aclView == null) {
            throw new UnsafeStorageException(target.toString(), "the file store has no access control list view");
        }
        UserPrincipal owner = aclView.getOwner();
        verifyProcessOwnsAclTarget(target, owner, label);
        List<AclEntry> entries = aclView.getAcl();
        if (entries == null || entries.isEmpty()) {
            throw new UnsafeStorageException(target.toString(), "the " + label + " has no access control list entries");
        }
        boolean hasOwnerAllow = false;
        for (AclEntry entry : entries) {
            if (entry.type() == AclEntryType.ALLOW) {
                if (!entry.principal().equals(owner)) {
                    throw new UnsafeStorageException(target.toString(), label + " grants access beyond its owner");
                }
                if (!entry.flags().contains(AclEntryFlag.INHERIT_ONLY) && !entry.permissions().isEmpty()) {
                    hasOwnerAllow = true;
                }
            }
        }
        if (!hasOwnerAllow) {
            throw new UnsafeStorageException(target.toString(), label + " has no owner allow access control entry");
        }
    }

    private void verifyProcessOwnsAclTarget(Path target, UserPrincipal owner, String label) {
        if (owner == null || owner.getName() == null || owner.getName().isBlank()) {
            throw new UnsafeStorageException(target.toString(), label + " has no owner principal");
        }
        String procUser = processOwnerSupplier.get();
        if (procUser == null || procUser.isBlank()) {
            throw new UnsafeStorageException(target.toString(),
                "cannot determine current process user to verify " + label + " ownership");
        }
        if (!principalMatchesProcessUser(owner.getName(), procUser)) {
            throw new UnsafeStorageException(target.toString(),
                label + " owner " + owner.getName() + " does not match current process user " + procUser);
        }
    }

    /**
     * Compares an ACL owner principal against the current process user using case-insensitive exact matching.
     * Blank values and strings containing control, format, or invalid Unicode characters are rejected before comparison.
     * Domain or machine prefixes are never stripped, so principals from different domains with the same account
     * name cannot match one another or an unqualified name.
     */
    static boolean principalMatchesProcessUser(String aclOwner, String procUser) {
        if (aclOwner == null || procUser == null
            || aclOwner.isBlank() || procUser.isBlank()
            || Utf8Text.hasInvalidOrHiddenCharacters(aclOwner)
            || Utf8Text.hasInvalidOrHiddenCharacters(procUser)) {
            return false;
        }
        String a = aclOwner.toLowerCase(Locale.ROOT);
        String b = procUser.toLowerCase(Locale.ROOT);
        return a.equals(b);
    }

    private UnsafeStorageException refusal(Path path, Exception cause, List<Path> left) {
        String reason = "it could not be made private to its owner";
        if (!left.isEmpty()) {
            reason += "; " + left + " could not be removed again and is left with the rights it inherited (a later run uses an existing folder as it is, it does not look at its rights)";
        }
        return new UnsafeStorageException(path.toString(), reason, cause);
    }

    private List<Path> removeAll(List<Path> paths, Exception failure) {
        List<Path> left = new ArrayList<>();
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
                left.add(path);
            }
        }
        return left;
    }

    private void protect(Path path, boolean folder) throws IOException {
        AclFileAttributeView view = view(path);
        view.setAcl(List.of(fullControl(view.getOwner(), folder)));
    }

    private AclEntry fullControl(UserPrincipal principal, boolean inheritable) {
        AclEntry.Builder entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal).setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (inheritable) {
            entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        return entry.build();
    }

    private AclFileAttributeView view(Path path) {
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new UnsafeStorageException(path.toString(), "the file store has no access control list view");
        }
        return view;
    }
}
