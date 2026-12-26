package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.ProtectionCheck;
import io.github.jaeseongs95.opermand.app.storage.StorageArea;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The guard of the file stores as the use cases ask it: a folder is created private, one that exists is used, one that cannot be is the answer "unprotected". */
@VeridgerKind("SEC")
class PrivateStorageProtectionTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0583")
    @Test
    @DisplayName("S3-UC-06, folders that do not exist yet are created private to their owner and are accepted; a second check accepts them too")
    void missingFoldersAreCreatedPrivate(@TempDir Path base) throws IOException {
        PrivateStorageProtection protection = new PrivateStorageProtection(new StorageRoots(base.resolve("artifacts"), base.resolve("outputs")), TestStorage.rules());

        assertThat(protection.check()).isEqualTo(new ProtectionCheck.Protected());
        assertThat(Files.isDirectory(base.resolve("artifacts"))).isTrue();
        assertThat(Files.isDirectory(base.resolve("outputs"))).isTrue();
        assertThat(Files.isDirectory(base.resolve("attachments"))).isTrue();
        assertThat(Files.isDirectory(base.resolve("keyring"))).isTrue();
        TestStorage.assertOwnerOnly(base.resolve("artifacts"));
        TestStorage.assertOwnerOnly(base.resolve("outputs"));
        TestStorage.assertOwnerOnly(base.resolve("attachments"));
        TestStorage.assertOwnerOnly(base.resolve("keyring"));
        assertThat(protection.check()).isEqualTo(new ProtectionCheck.Protected());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0584")
    @Test
    @DisplayName("folders that others can use are accepted as they are, so the start and the reapers are not held back by their rights")
    void anOpenFolderIsProtected(@TempDir Path base) throws IOException {
        Path artifacts = Files.createDirectory(base.resolve("artifacts"));
        Path outputs = Files.createDirectory(base.resolve("outputs"));
        Path attachments = Files.createDirectory(base.resolve("attachments"));
        Path keyring = Files.createDirectory(base.resolve("keyring"));
        TestStorage.openUp(artifacts);
        TestStorage.openUp(outputs);
        TestStorage.openUp(attachments);
        TestStorage.openUp(keyring);
        PrivateStorageProtection protection = new PrivateStorageProtection(new StorageRoots(artifacts, outputs, attachments, keyring), TestStorage.rules());

        assertThat(protection.check()).isEqualTo(new ProtectionCheck.Protected());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0585")
    @Test
    @DisplayName("a plain file where a folder should be is the answer unprotected, named by its area, with the cause kept; the answer is a value and nothing is thrown")
    void aFileInPlaceOfAFolderIsUnprotected(@TempDir Path base) throws IOException {
        Path outputs = Files.writeString(base.resolve("outputs"), "keep");
        PrivateStorageProtection protection = new PrivateStorageProtection(new StorageRoots(base.resolve("artifacts"), outputs), TestStorage.rules());

        ProtectionCheck check = protection.check();

        assertThat(check).isInstanceOfSatisfying(ProtectionCheck.Unprotected.class, unprotected -> {
            assertThat(unprotected.area()).isEqualTo(StorageArea.OUTPUTS);
            assertThat(unprotected.cause()).isInstanceOf(UnsafeStorageException.class).hasMessageEndingWith(": not a folder");
        });
        assertThat(Files.readString(outputs)).isEqualTo("keep");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0586")
    @Test
    @DisplayName("a file store that cannot make a folder private is the answer unprotected and the folders are not created")
    void aFileStoreWithoutARuleIsUnprotected(@TempDir Path base) {
        PrivateStorageProtection protection = new PrivateStorageProtection(new StorageRoots(base.resolve("artifacts"), base.resolve("outputs")), new PrivateStorages(List.of()));

        assertThat(protection.check()).isInstanceOfSatisfying(ProtectionCheck.Unprotected.class, unprotected -> {
            assertThat(unprotected.area()).isEqualTo(StorageArea.ARTIFACTS);
            assertThat(unprotected.cause()).isInstanceOf(UnsafeStorageException.class);
        });
        assertThat(base.resolve("artifacts")).doesNotExist();
        assertThat(base.resolve("outputs")).doesNotExist();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0587")
    @Test
    @DisplayName("propagates unexpected programming exceptions instead of wrapping them as Unprotected")
    void propagatesUnexpectedRuntimeExceptions(@TempDir Path base) {
        PrivateStorages buggyStorages = new PrivateStorages(List.of(), _ -> {
            throw new IllegalStateException("unexpected bug");
        });
        PrivateStorageProtection protection = new PrivateStorageProtection(
            new StorageRoots(base.resolve("artifacts"), base.resolve("outputs")), buggyStorages
        );
        org.assertj.core.api.Assertions.assertThatThrownBy(protection::check)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("unexpected bug");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0588")
    @Test
    @DisplayName("refuses linked data directory (NTFS junction on Windows, symlink on POSIX) with zero directories created inside external target")
    void linkedDataDirectoryIsRejectedWithoutCreatingSubdirectories(@TempDir Path base) throws Exception {
        Path externalTarget = Files.createDirectories(base.resolve("external-target"));
        Path linkedDataDir = createDirectoryLink(base.resolve("linked-data"), externalTarget);
        try {
            StorageRoots roots = new StorageRoots(linkedDataDir.resolve("artifacts"), linkedDataDir.resolve("outputs"));
            PrivateStorageProtection protection = new PrivateStorageProtection(roots, TestStorage.rules());

            assertThat(protection.check()).isInstanceOfSatisfying(ProtectionCheck.Unprotected.class, unprotected -> {
                assertThat(unprotected.area()).isEqualTo(StorageArea.ARTIFACTS);
                assertThat(unprotected.cause()).isInstanceOf(UnsafeStorageException.class);
            });
            assertThat(Files.exists(externalTarget.resolve("artifacts"), LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(externalTarget.resolve("outputs"), LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(externalTarget.resolve("attachments"), LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(externalTarget.resolve("keyring"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            Files.deleteIfExists(linkedDataDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0589")
    @Test
    @DisplayName("refuses linked area folder before creating any sibling area folders")
    void linkedAreaFolderIsRejectedBeforeCreatingEarlierAreas(@TempDir Path base) throws Exception {
        Path externalOutputs = Files.createDirectories(base.resolve("external-outputs"));
        Path dataDir = Files.createDirectories(base.resolve("data"));
        Path linkedOutputs = createDirectoryLink(dataDir.resolve("outputs"), externalOutputs);
        try {
            StorageRoots roots = new StorageRoots(dataDir.resolve("artifacts"), linkedOutputs);
            PrivateStorageProtection protection = new PrivateStorageProtection(roots, TestStorage.rules());

            assertThat(protection.check()).isInstanceOfSatisfying(ProtectionCheck.Unprotected.class, unprotected -> {
                assertThat(unprotected.area()).isEqualTo(StorageArea.OUTPUTS);
                assertThat(unprotected.cause()).isInstanceOf(UnsafeStorageException.class);
            });
            assertThat(Files.exists(dataDir.resolve("artifacts"), LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(dataDir.resolve("attachments"), LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(dataDir.resolve("keyring"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            Files.deleteIfExists(linkedOutputs);
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.store.TestStorage.createDirectoryLink(link, target);
    }
}
