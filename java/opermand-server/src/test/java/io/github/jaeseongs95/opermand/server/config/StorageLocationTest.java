package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class StorageLocationTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4281")
    @Test
    @DisplayName("accepts local filesystem supporting POSIX or ACL views (including non-existent child directory)")
    void acceptsLocalFilesystem(@TempDir Path dir) {
        StorageLocationValidator validator = new StorageLocationValidator();
        StorageLocationValidator.CheckResult result = validator.validate(dir.resolve("future-data-dir"));
        assertThat(result.posixSupported() || result.aclSupported()).isTrue();
        assertThat(result.networkFilesystem()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4282")
    @Test
    @DisplayName("refuses filesystem supporting neither posix nor acl with store name, type, missing views, and remediation")
    void refusesUnsupportedFilesystem(@TempDir Path dir) {
        StorageLocationValidator validator = new StorageLocationValidator(_ -> new SyntheticFileStore("usb-stick", "vfat", false, false));

        assertThatThrownBy(() -> validator.validate(dir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("usb-stick")
            .hasMessageContaining("vfat")
            .hasMessageContaining("posix")
            .hasMessageContaining("acl")
            .hasMessageContaining("remediation");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4283")
    @Test
    @DisplayName("flags network filesystems (NFS/CIFS) as networkFilesystem=true and wraps IOException in UnsafeStorageException")
    void detectsNetworkFilesystemsAndWrapsIoFailure(@TempDir Path dir) {
        StorageLocationValidator nfsValidator = new StorageLocationValidator(_ -> new SyntheticFileStore("nas:/data", "nfs4", true, false));
        StorageLocationValidator.CheckResult nfsResult = nfsValidator.validate(dir);
        assertThat(nfsResult.networkFilesystem()).isTrue();
        assertThat(nfsResult.posixSupported()).isTrue();

        StorageLocationValidator cifsValidator = new StorageLocationValidator(_ -> new SyntheticFileStore("//server/share", "cifs", false, true));
        assertThat(cifsValidator.validate(dir).networkFilesystem()).isTrue();

        StorageLocationValidator failing = new StorageLocationValidator(_ -> {
            throw new IOException("mount unavailable");
        });
        assertThatThrownBy(() -> failing.validate(dir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("IOException")
            .hasCauseInstanceOf(IOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4284")
    @Test
    @DisplayName("rejects UNC, mixed-slash UNC, and Win32 device paths before any filesystem I/O")
    void rejectsUncAndDevicePathsBeforeFilesystemIo(@TempDir Path dir) {
        StorageLocationValidator noIoValidator = new StorageLocationValidator(path -> {
            throw new AssertionError("Filesystem I/O should not execute for UNC/device path: " + path);
        });

        for (String unsafeRaw : new String[] {
            "\\\\fileserver\\share\\opermand",
            "//fileserver/share/opermand",
            "\\/fileserver/share/opermand",
            "/\\fileserver/share/opermand",
            "\\\\?\\UNC\\fileserver\\share\\opermand",
            "\\\\.\\PIPE\\opermand"
        }) {
            assertThatThrownBy(() -> noIoValidator.validate(unsafeRaw))
                .isInstanceOf(UnsafeStorageException.class);
        }

        // Direct Path overload must also reject before any Files.* call even without invoking resolver
        assertThatThrownBy(() -> noIoValidator.validate(Path.of("\\\\fileserver\\share\\opermand")))
            .isInstanceOf(UnsafeStorageException.class);
        Path uncSlash = Path.of("//fileserver/share/opermand");
        if (StorageLocationValidator.isUncOrDevicePath(uncSlash.toString())) {
            assertThatThrownBy(() -> noIoValidator.validate(uncSlash))
                .isInstanceOf(UnsafeStorageException.class);
        }
        assertThat(StorageLocationValidator.isUncOrDevicePath(dir.toString())).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath(null)).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("")).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("a")).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("/")).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("\\")).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("/var/lib/opermand")).isFalse();
        assertThat(StorageLocationValidator.isUncOrDevicePath("\\relative\\path")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4285")
    @Test
    @DisplayName("validate(String) rejects null or blank values and trims valid local directory strings")
    void validatesRawStringDataDir(@TempDir Path dir) {
        StorageLocationValidator validator = new StorageLocationValidator();
        assertThatThrownBy(() -> validator.validate((String) null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> validator.validate("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");

        StorageLocationValidator.CheckResult result = validator.validate("  " + dir.resolve("trimmed-child") + "  ");
        assertThat(result.posixSupported() || result.aclSupported()).isTrue();
        assertThat(result.networkFilesystem()).isFalse();
    }

    private static final class SyntheticFileStore extends FileStore {

        private final String name;
        private final String type;
        private final boolean posix;
        private final boolean acl;

        private SyntheticFileStore(String name, String type, boolean posix, boolean acl) {
            this.name = name;
            this.type = type;
            this.posix = posix;
            this.acl = acl;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String type() {
            return type;
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public long getTotalSpace() {
            return 1024L;
        }

        @Override
        public long getUsableSpace() {
            return 1024L;
        }

        @Override
        public long getUnallocatedSpace() {
            return 1024L;
        }

        @Override
        public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
            return false;
        }

        @Override
        public boolean supportsFileAttributeView(String name) {
            return ("posix".equals(name) && posix) || ("acl".equals(name) && acl);
        }

        @Override
        public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
            return null;
        }

        @Override
        public Object getAttribute(String attribute) {
            return null;
        }
    }
}
