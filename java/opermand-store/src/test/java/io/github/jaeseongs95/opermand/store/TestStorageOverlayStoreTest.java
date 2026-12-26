package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.FileStore;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class TestStorageOverlayStoreTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4116")
    @Test
    @DisplayName("isCandidateStore allows backing-store regular files on OverlayFS while rejecting directories, non-overlay foreign mounts, and excluded pseudo/network filesystems")
    void isCandidateStoreHandlesOverlayAndExclusions() {
        FileStore overlayRoot = store("overlay-root", "overlay");
        FileStore overlayFsRoot = store("overlayfs-root", "OverlayFS");
        FileStore ext4Backing = store("host-ext4", "ext4");
        FileStore xfsBacking = store("host-xfs", "xfs");
        FileStore ext4Root = store("local-ext4", "ext4");
        FileStore ntfsRoot = store("local-ntfs", "NTFS");
        FileStore nullTypeStore = store("unknown", null);

        // OverlayFS root allows regular files backed by lower-layer host filesystems (ext4/xfs), but NOT directories
        assertThat(TestStorage.isCandidateStore(ext4Backing, overlayRoot, true)).isTrue();
        assertThat(TestStorage.isCandidateStore(xfsBacking, overlayFsRoot, true)).isTrue();
        assertThat(TestStorage.isCandidateStore(ext4Backing, overlayRoot, false)).isFalse();
        assertThat(TestStorage.isCandidateStore(xfsBacking, overlayFsRoot, false)).isFalse();

        // Same FileStore is allowed for both regular files and directories unless excluded
        assertThat(TestStorage.isCandidateStore(overlayRoot, overlayRoot, false)).isTrue();
        assertThat(TestStorage.isCandidateStore(ext4Root, ext4Root, true)).isTrue();
        assertThat(TestStorage.isCandidateStore(ntfsRoot, ntfsRoot, false)).isTrue();

        // Non-overlay root rejects different FileStore even for regular files
        assertThat(TestStorage.isCandidateStore(ext4Backing, ext4Root, true)).isFalse();
        assertThat(TestStorage.isCandidateStore(xfsBacking, ntfsRoot, true)).isFalse();
        assertThat(TestStorage.isCandidateStore(ext4Backing, nullTypeStore, true)).isFalse();

        // Pseudo-filesystems and network mounts are always excluded, even on OverlayFS root
        for (String excludedType : List.of("proc", "sysfs", "tmpfs", "devtmpfs", "cgroup2", "nfs", "nfs4", "cifs", "smb3", "sshfs", "9p", "TMPFS")) {
            FileStore excluded = store("mnt-" + excludedType, excludedType);
            assertThat(TestStorage.isCandidateStore(excluded, overlayRoot, true))
                .as("excluded store type %s on overlay root", excludedType)
                .isFalse();
            assertThat(TestStorage.isCandidateStore(excluded, excluded, true))
                .as("excluded store type %s matching self", excludedType)
                .isFalse();
        }
    }

    private static FileStore store(String name, String type) {
        return new SyntheticFileStore(name, type);
    }

    private static final class SyntheticFileStore extends FileStore {
        private final String name;
        private final String type;

        private SyntheticFileStore(String name, String type) {
            this.name = name;
            this.type = type;
        }

        @Override public String name() { return name; }
        @Override public String type() { return type; }
        @Override public boolean isReadOnly() { return false; }
        @Override public long getTotalSpace() { return 0L; }
        @Override public long getUsableSpace() { return 0L; }
        @Override public long getUnallocatedSpace() { return 0L; }
        @Override public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) { return false; }
        @Override public boolean supportsFileAttributeView(String name) { return false; }
        @Override public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) { return null; }
        @Override public Object getAttribute(String attribute) { return null; }

        @Override
        public boolean equals(Object other) {
            return other instanceof SyntheticFileStore s
                && Objects.equals(name, s.name)
                && Objects.equals(type, s.type);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, type);
        }
    }
}
