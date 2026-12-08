package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;

/**
 * Validates the filesystem backing {@code BRIDGE_DATA_DIR} at startup:
 * <ul>
 *   <li>Requires POSIX permission bits ({@code posix}) or Windows/NFSv4 ACLs ({@code acl}) so private directories and files cannot be created with wide permissions.
 *   <li>Logs a clear warning when the backing store appears to be a network filesystem (e.g. NFS, CIFS/SMB) where embedded H2 file locking is unreliable.
 * </ul>
 */
@Component
public class StorageLocationValidator {

    private static final Logger LOG = LoggerFactory.getLogger(StorageLocationValidator.class);

    private static final Set<String> NETWORK_FS_TYPES = Set.of(
        "nfs", "nfs4", "cifs", "smb", "smb2", "smb3", "smbfs", "fuse.sshfs", "sshfs", "webdav", "glusterfs", "ceph", "afpfs"
    );

    /** Functional abstraction for resolving the {@link FileStore} of a path so tests can exercise unsupported or network stores without mocks. */
    @FunctionalInterface
    public interface FileStoreResolver {
        FileStore resolve(Path existingPath) throws IOException;
    }

    /** Result of validating a data directory location. */
    public record CheckResult(String storeName, String storeType, boolean posixSupported, boolean aclSupported, boolean networkFilesystem) {
    }

    private final FileStoreResolver resolver;

    @Autowired
    public StorageLocationValidator() {
        this(Files::getFileStore);
    }

    public StorageLocationValidator(FileStoreResolver resolver) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    /**
     * Validates a raw {@code BRIDGE_DATA_DIR} string before path resolution so UNC or Win32 device paths are
     * rejected before any OS filesystem or SMB lookup.
     */
    public CheckResult validate(String rawDataDir) {
        if (rawDataDir == null || rawDataDir.isBlank()) {
            throw new IllegalArgumentException("BRIDGE_DATA_DIR must not be blank");
        }
        String trimmed = rawDataDir.trim();
        if (isUncOrDevicePath(trimmed)) {
            throw new UnsafeStorageException(trimmed, "UNC network share and Win32 device paths are not permitted for BRIDGE_DATA_DIR");
        }
        return validate(Path.of(trimmed));
    }

    /**
     * Validates that {@code dataDir} resides on a filesystem supporting POSIX or ACL views.
     *
     * @throws UnsafeStorageException when the filesystem cannot be probed or supports neither {@code posix} nor {@code acl}
     */
    public CheckResult validate(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        String raw = dataDir.toString();
        if (isUncOrDevicePath(raw)) {
            throw new UnsafeStorageException(raw, "UNC network share and Win32 device paths are not permitted for BRIDGE_DATA_DIR");
        }
        Path anchor = nearestExisting(dataDir);
        FileStore store;
        try {
            store = resolver.resolve(anchor);
        } catch (IOException ex) {
            throw new UnsafeStorageException(dataDir.toString(),
                "cannot inspect file store for BRIDGE_DATA_DIR (" + ex.getClass().getSimpleName() + "); ensure the path or its parent exists and is accessible");
        }
        return validateStore(dataDir, store);
    }

    /** Validates an already-resolved {@link FileStore} for {@code dataDir}. */
    public CheckResult validateStore(Path dataDir, FileStore store) {
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(store, "store");
        boolean posix = store.supportsFileAttributeView("posix");
        boolean acl = store.supportsFileAttributeView("acl");
        String storeName = store.name() != null ? store.name() : "(unnamed)";
        String storeType = store.type() != null ? store.type() : "(unknown)";

        if (!posix && !acl) {
            throw new UnsafeStorageException(dataDir.toString(),
                "file store '" + storeName + "' (type=" + storeType + ") supports neither 'posix' nor 'acl' file attribute views; "
                    + "remediation: move BRIDGE_DATA_DIR to a local filesystem that supports POSIX permissions (ext4, xfs, apfs) or Windows ACLs (NTFS)");
        }

        boolean network = isNetworkType(storeType);
        if (network) {
            LOG.warn("BRIDGE_DATA_DIR '{}' is located on a network filesystem (store='{}', type='{}'); "
                + "embedded H2 file locking on network filesystems is unreliable and may cause corruption. Move BRIDGE_DATA_DIR to local storage.",
                dataDir, storeName, storeType);
        }
        return new CheckResult(storeName, storeType, posix, acl, network);
    }

    private static boolean isNetworkType(String storeType) {
        String lower = storeType.toLowerCase(Locale.ROOT);
        if (NETWORK_FS_TYPES.contains(lower)) {
            return true;
        }
        return lower.startsWith("nfs") || lower.startsWith("smb") || lower.startsWith("cifs");
    }

    static boolean isUncOrDevicePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String p = rawPath.trim();
        if (p.length() >= 2) {
            char c0 = p.charAt(0);
            char c1 = p.charAt(1);
            if ((c0 == '\\' || c0 == '/') && (c1 == '\\' || c1 == '/')) {
                return true;
            }
        }
        String upper = p.toUpperCase(Locale.ROOT).replace('/', '\\');
        return upper.startsWith("\\\\?\\UNC\\") || upper.startsWith("\\\\.\\");
    }

    private static Path nearestExisting(Path path) {
        Path current = path.toAbsolutePath().normalize();
        while (current.getParent() != null && !Files.exists(current)) {
            current = current.getParent();
        }
        return current;
    }
}
