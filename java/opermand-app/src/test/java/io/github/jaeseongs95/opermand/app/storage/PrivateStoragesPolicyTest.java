package io.github.jaeseongs95.opermand.app.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class PrivateStoragesPolicyTest {

    private static FileStore fakeStore(String type, boolean posix) {
        return new FileStore() {
            @Override
            public String name() {
                return "fake-" + type;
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
                return 0;
            }

            @Override
            public long getUsableSpace() {
                return 0;
            }

            @Override
            public long getUnallocatedSpace() {
                return 0;
            }

            @Override
            public boolean supportsFileAttributeView(Class<? extends java.nio.file.attribute.FileAttributeView> v) {
                return false;
            }

            @Override
            public boolean supportsFileAttributeView(String name) {
                return "posix".equals(name) && posix;
            }

            @Override
            public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> typeClass) {
                return null;
            }

            @Override
            public Object getAttribute(String attribute) {
                return null;
            }

            @Override
            public String toString() {
                return "fake-" + type;
            }
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0484")
    @Test
    @DisplayName("FAT/exFAT and unprotected stores return structured StoreCapability diagnostics and throw UnsafeStorageException")
    void handlesUnprotectedAndFatExfatStoresExplicitly(@TempDir Path dir) throws IOException {
        Path key = Files.writeString(dir.resolve("id_ed25519"), "key");

        PrivateStorages fatStorages = new PrivateStorages(
            List.of(new PosixPrivateStorage(), new AclPrivateStorage()),
            ignored -> fakeStore("exFAT", false));

        PrivateStorages.StoreCapability exfat = fatStorages.inspectStore(key);
        assertThat(exfat).isInstanceOfSatisfying(PrivateStorages.StoreCapability.Unsupported.class, unsupported -> {
            assertThat(unsupported.storeType()).isEqualTo("exFAT");
            assertThat(unsupported.removableFatFamily()).isTrue();
            assertThat(unsupported.reason()).contains("FAT/exFAT").contains("supports neither permission bits (posix) nor an access control list (acl)");
        });
        assertThatThrownBy(() -> fatStorages.ruleFor(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("FAT/exFAT");

        PrivateStorages unknownStorages = new PrivateStorages(
            List.of(new PosixPrivateStorage(), new AclPrivateStorage()),
            ignored -> fakeStore("tmpfs-noacl", false));
        assertThat(unknownStorages.inspectStore(key)).isInstanceOfSatisfying(PrivateStorages.StoreCapability.Unsupported.class, unsupported -> {
            assertThat(unsupported.removableFatFamily()).isFalse();
            assertThat(unsupported.reason()).contains("supports neither permission bits (posix) nor an access control list (acl)");
        });

        PrivateStorages supportedStorages = new PrivateStorages(
            List.of(new PosixPrivateStorage()),
            ignored -> fakeStore("ext4", true));
        assertThat(supportedStorages.inspectStore(key)).isInstanceOfSatisfying(PrivateStorages.StoreCapability.Supported.class,
            supported -> assertThat(supported.storeType()).isEqualTo("ext4"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0485")
    @Test
    @DisplayName("PosixPrivateStorage and AclPrivateStorage enforce strict owner-only permissions on private key files")
    void enforcesOwnerOnlyPermissionsOnPosixAndAcl(@TempDir Path dir) throws IOException {
        Path key = Files.writeString(dir.resolve("id_key"), "key-material");

        PosixPrivateStorage strict0600 = new PosixPrivateStorage(p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        assertThatCode(() -> strict0600.verifyOwnerOnly(key)).doesNotThrowAnyException();

        PosixPrivateStorage strict0400 = new PosixPrivateStorage(p -> Set.of(PosixFilePermission.OWNER_READ));
        assertThatCode(() -> strict0400.verifyOwnerOnly(key)).doesNotThrowAnyException();

        PosixPrivateStorage wideGroup = new PosixPrivateStorage(p -> Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ));
        assertThatThrownBy(() -> wideGroup.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("not restricted to owner");

        PosixPrivateStorage executable = new PosixPrivateStorage(p -> Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        assertThatThrownBy(() -> executable.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class);

        assertThatThrownBy(() -> strict0600.verifyOwnerOnly(dir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("not a regular file");

        UserPrincipal owner = () -> "alice";
        UserPrincipal everyone = () -> "Everyone";

        AclPrivateStorage ownerOnlyAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "alice");
        assertThatCode(() -> ownerOnlyAcl.verifyOwnerOnly(key)).doesNotThrowAnyException();

        AclPrivateStorage mismatchedOwnerAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "bob");
        assertThatThrownBy(() -> mismatchedOwnerAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        PosixPrivateStorage mismatchedUidPosix = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 999999,
            p -> 1000
        );
        assertThatThrownBy(() -> mismatchedUidPosix.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process uid");

        PosixPrivateStorage strict0700Dir = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            p -> 1000,
            p -> 1000
        );
        assertThatCode(() -> strict0700Dir.verifyOwnerOnlyDirectory(dir)).doesNotThrowAnyException();
        assertThatThrownBy(() -> strict0700Dir.verifyOwnerOnlyDirectory(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("not a directory");
        assertThatCode(() -> ownerOnlyAcl.verifyOwnerOnlyDirectory(dir)).doesNotThrowAnyException();
        assertThatThrownBy(() -> ownerOnlyAcl.verifyOwnerOnlyDirectory(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("not a directory");

        PosixPrivateStorage nullProcUidPosix = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null
        );
        assertThatCode(() -> nullProcUidPosix.verifyOwnerOnly(key)).doesNotThrowAnyException();

        PosixPrivateStorage posixMissingProcUser = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "alice",
            () -> null
        );
        assertThatThrownBy(() -> posixMissingProcUser.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("cannot determine current process user");

        PosixPrivateStorage posixBlankProcUser = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "alice",
            () -> "   "
        );
        assertThatThrownBy(() -> posixBlankProcUser.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("cannot determine current process user");

        PosixPrivateStorage posixMissingOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> null,
            () -> "alice"
        );
        assertThatThrownBy(() -> posixMissingOwner.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no owner principal");

        PosixPrivateStorage posixCrossDomainOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "EVIL\\alice",
            () -> "alice"
        );
        assertThatThrownBy(() -> posixCrossDomainOwner.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        PosixPrivateStorage posixCaseMismatchOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "Alice",
            () -> "alice"
        );
        assertThatThrownBy(() -> posixCaseMismatchOwner.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        PosixPrivateStorage posixDomainCaseMismatchOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "DOMAIN\\alice",
            () -> "domain\\alice"
        );
        assertThatThrownBy(() -> posixDomainCaseMismatchOwner.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        PosixPrivateStorage posixExactOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "alice",
            () -> "alice"
        );
        assertThatCode(() -> posixExactOwner.verifyOwnerOnly(key)).doesNotThrowAnyException();

        PosixPrivateStorage posixControlCharOwner = new PosixPrivateStorage(
            p -> Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            p -> 1000,
            p -> null,
            p -> "alice\0",
            () -> "alice"
        );
        assertThatThrownBy(() -> posixControlCharOwner.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser("alice", "alice")).isTrue();
        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser("Alice", "alice")).isFalse();
        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser("alice\0", "alice")).isFalse();
        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser("alice\n", "alice")).isFalse();
        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser("alice\t", "alice")).isFalse();
        assertThat(PosixPrivateStorage.ownerNameMatchesProcessUser(" alice", "alice")).isFalse();

        assertThat(AclPrivateStorage.principalMatchesProcessUser("DOMAIN\\alice", "domain\\alice")).isTrue();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("EVIL\\alice", "alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("alice", "EVIL\\alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("DOMAIN\\alice", "OTHER\\alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("DOMAIN\\alice\0", "DOMAIN\\alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("DOMAIN\\alice\n", "DOMAIN\\alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("alice\t", "alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser(" alice", "alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser(null, "alice")).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("alice", null)).isFalse();
        assertThat(AclPrivateStorage.principalMatchesProcessUser("   ", "   ")).isFalse();

        AclPrivateStorage inheritOnlyEmptyOwnerAllow = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setFlags(AclEntryFlag.INHERIT_ONLY).build())), () -> "alice");
        assertThatThrownBy(() -> inheritOnlyEmptyOwnerAllow.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no owner allow");

        AclPrivateStorage emptyPermOwnerAllow = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner).build())), () -> "alice");
        assertThatThrownBy(() -> emptyPermOwnerAllow.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no owner allow");

        AclPrivateStorage nullProcOwnerAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> null);
        assertThatThrownBy(() -> nullProcOwnerAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("cannot determine current process user");
        assertThatThrownBy(() -> nullProcOwnerAcl.verifyOwnerOnlyDirectory(dir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("cannot determine current process user");

        AclPrivateStorage blankProcOwnerAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "   ");
        assertThatThrownBy(() -> blankProcOwnerAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("cannot determine current process user");

        UserPrincipal evilDomainOwner = () -> "EVIL\\alice";
        AclPrivateStorage crossDomainAcl = new AclPrivateStorage(p -> fakeAclView(evilDomainOwner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(evilDomainOwner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "alice");
        assertThatThrownBy(() -> crossDomainAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("does not match current process user");

        AclPrivateStorage missingOwnerPrincipalAcl = new AclPrivateStorage(p -> fakeAclView(null, List.of()), () -> "alice");
        assertThatThrownBy(() -> missingOwnerPrincipalAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no owner principal");

        AclPrivateStorage sharedAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build(),
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "alice");
        assertThatThrownBy(() -> sharedAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("beyond its owner");

        AclPrivateStorage emptyAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of()), () -> "alice");
        assertThatThrownBy(() -> emptyAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no access control list entries");

        AclPrivateStorage noOwnerAllowAcl = new AclPrivateStorage(p -> fakeAclView(owner, List.of(
            AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(everyone)
                .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build())), () -> "alice");
        assertThatThrownBy(() -> noOwnerAllowAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no owner allow");

        AclPrivateStorage missingView = new AclPrivateStorage(p -> null);
        assertThatThrownBy(() -> missingView.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no access control list view");

        AclPrivateStorage nullAcl = new AclPrivateStorage(p -> fakeAclView(owner, null), () -> "alice");
        assertThatThrownBy(() -> nullAcl.verifyOwnerOnly(key))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("no access control list entries");
        assertThatThrownBy(() -> ownerOnlyAcl.verifyOwnerOnly(dir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("not a regular file");

        PrivateStorages enforcedPosix = new PrivateStorages(List.of(wideGroup), p -> fakeStore("ext4", true));
        assertThatThrownBy(() -> enforcedPosix.requireOwnerOnlyFile(key)).isInstanceOf(UnsafeStorageException.class);

        // Minimal PrivateStorage implementation must fail closed (UnsafeStorageException) if verify methods are not overridden
        PrivateStorage incomplete = new PrivateStorage() {
            @Override public boolean supports(FileStore store) { return true; }
            @Override public void createFolder(Path folder) {}
            @Override public java.nio.channels.FileChannel open(Path file, Set<? extends java.nio.file.OpenOption> options) {
                throw new IllegalStateException("open not expected");
            }
        };
        assertThatThrownBy(() -> incomplete.verifyOwnerOnly(key)).isInstanceOf(UnsafeStorageException.class);
        assertThatThrownBy(() -> incomplete.verifyOwnerOnlyDirectory(dir)).isInstanceOf(UnsafeStorageException.class);
    }

    private static AclFileAttributeView fakeAclView(UserPrincipal owner, List<AclEntry> entries) {
        return new AclFileAttributeView() {
            @Override
            public String name() {
                return "acl";
            }

            @Override
            public UserPrincipal getOwner() {
                return owner;
            }

            @Override
            public void setOwner(UserPrincipal newOwner) {
            }

            @Override
            public List<AclEntry> getAcl() {
                return entries;
            }

            @Override
            public void setAcl(List<AclEntry> acl) {
            }
        };
    }
}
