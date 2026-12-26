package io.github.jaeseongs95.opermand.server.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class LocalFileSecretStoreTest {

    private static PrivateStorages privateStorages() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    private static Path createPrivateDir(Path root) throws IOException {
        Path secretDir = root.resolve("secrets");
        privateStorages().createFolder(secretDir);
        return secretDir;
    }

    private static void writePrivateSecret(Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = privateStorages().open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                if (channel.write(buf) <= 0) {
                    throw new IOException("Zero bytes written to " + file);
                }
            }
        }
    }

    private static void writePrivateSecret(Path file, String text) throws IOException {
        writePrivateSecret(file, text.getBytes(StandardCharsets.UTF_8));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0959")
    @Test
    @DisplayName("resolves secret://file/<name> from BRIDGE_SECRET_STORE_DIR and strips trailing line endings")
    void resolvesSecretAndStripsTrailingNewlines(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateDir(dir);
        writePrivateSecret(secretDir.resolve("ssh-pass"), "s3cr3t-pass\r\n");
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);

        assertThat(store.provider()).isEqualTo("file");
        assertThat(store.resolve(SecretReference.parse("secret://file/ssh-pass")))
            .isEqualTo(SecretValue.of("s3cr3t-pass"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0960")
    @Test
    @DisplayName("rejects unconfigured dir, wrong provider, missing file, directory entry, and empty file")
    void rejectsInvalidEntriesWithoutLeakingValues(@TempDir Path dir) throws Exception {
        LocalFileSecretStore unconfigured = new LocalFileSecretStore(null);
        assertThatThrownBy(() -> unconfigured.resolve(SecretReference.parse("secret://file/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("BRIDGE_SECRET_STORE_DIR");

        Path secretDir = createPrivateDir(dir);
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://vault/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Expected provider 'file'");

        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/missing")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("not found");

        Files.createDirectory(secretDir.resolve("subdir"));
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/subdir")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("not a regular file");

        // Regular subdirectories named "junction" or under a path containing "symbolic link"
        // must be classified by structured UnsafeStorageException.Reason rather than message text.
        Files.createDirectory(secretDir.resolve("junction"));
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/junction")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Secret entry is not a regular file")
            .hasMessageNotContaining("Symbolic links");

        Path symlinkNamedParent = createPrivateDir(Files.createDirectories(dir.resolve("symbolic link dir")));
        Files.createDirectory(symlinkNamedParent.resolve("entry"));
        LocalFileSecretStore symlinkNamedStore = new LocalFileSecretStore(symlinkNamedParent);
        assertThatThrownBy(() -> symlinkNamedStore.resolve(SecretReference.parse("secret://file/entry")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Secret entry is not a regular file")
            .hasMessageNotContaining("Symbolic links");

        writePrivateSecret(secretDir.resolve("empty"), "\r\n");
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/empty")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("empty");

        LocalFileSecretStore missingDirStore = new LocalFileSecretStore(secretDir.resolve("no-such-dir"));
        assertThatThrownBy(() -> missingDirStore.resolve(SecretReference.parse("secret://file/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("does not exist");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0961")
    @Test
    @Tag("fs-links")
    @DisplayName("rejects symbolic links without leaking secret target contents")
    void rejectsSymbolicLinksWithoutLeakingValues(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateDir(dir);
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);
        Path outside = Files.writeString(dir.resolve("real-target"), "outside-secret", StandardCharsets.UTF_8);
        Path link = secretDir.resolve("linked-secret");
        boolean linked;
        try {
            Files.createSymbolicLink(link, outside);
            linked = true;
        } catch (UnsupportedOperationException | IOException ex) {
            linked = false;
        }
        assertThat(linked).as("this test is tagged fs-links and requires symbolic link creation support").isTrue();

        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/linked-secret")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Symbolic links")
            .hasMessageNotContaining("outside-secret");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0962")
    @Test
    @DisplayName("rejects secret files exceeding MAX_SECRET_BYTES without leaking contents")
    void rejectsOversizedSecretFileWithoutLeakingValues(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateDir(dir);
        String oversized = "OVERSIZE_MARKER_" + "A".repeat(LocalFileSecretStore.MAX_SECRET_BYTES);
        writePrivateSecret(secretDir.resolve("too-big"), oversized);
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);

        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/too-big")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("maximum size")
            .hasMessageNotContaining("OVERSIZE_MARKER_");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0963")
    @Test
    @DisplayName("rejects invalid UTF-8 bytes in secret files without leaking raw content")
    void rejectsInvalidUtf8Bytes(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateDir(dir);
        writePrivateSecret(secretDir.resolve("bad-utf8"), new byte[] {(byte) 0xFF, (byte) 0xFE, 0x41});
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);

        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/bad-utf8")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("UTF-8");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0964")
    @Test
    @DisplayName("rejects wide directory and file permissions on POSIX/NTFS and via PrivateStorages policy")
    void rejectsWideDirectoryOrFilePermissions(@TempDir Path dir) throws Exception {
        Path wideDir = dir.resolve("wide-dir");
        Files.createDirectories(wideDir);
        PosixFileAttributeView dirPosix = Files.getFileAttributeView(wideDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dirPosix != null) {
            dirPosix.setPermissions(PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Files.writeString(wideDir.resolve("secret-1"), "top-secret-value", StandardCharsets.UTF_8);

        LocalFileSecretStore wideDirStore = new LocalFileSecretStore(wideDir);
        assertThatThrownBy(() -> wideDirStore.resolve(SecretReference.parse("secret://file/secret-1")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("owner-only")
            .hasMessageNotContaining("top-secret-value");

        Path strictDir = createPrivateDir(dir);
        Path wideFile = strictDir.resolve("wide-file");
        writePrivateSecret(wideFile, "wide-secret-value");
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.widenFileReadPermission(wideFile);
        LocalFileSecretStore strictDirStore = new LocalFileSecretStore(strictDir);
        assertThatThrownBy(() -> strictDirStore.resolve(SecretReference.parse("secret://file/wide-file")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("owner-only")
            .hasMessageNotContaining("wide-secret-value");

        LocalFileSecretStore policyStore = policyRejectingStore(strictDir);
        writePrivateSecret(strictDir.resolve("policy-checked"), "policy-secret-value");
        assertThatThrownBy(() -> policyStore.resolve(SecretReference.parse("secret://file/policy-checked")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("owner-only")
            .hasMessageNotContaining("policy-secret-value");

        // Regular file passed as storeDir, missing entry & directory entry rejected
        Path notADir = Files.writeString(dir.resolve("regular-as-dir"), "x", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> new LocalFileSecretStore(notADir).resolve(SecretReference.parse("secret://file/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("does not exist");
        Files.createDirectories(strictDir.resolve("subdir-entry"));
        assertThatThrownBy(() -> strictDirStore.resolve(SecretReference.parse("secret://file/missing-entry")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("not found");
        assertThatThrownBy(() -> strictDirStore.resolve(SecretReference.parse("secret://file/subdir-entry")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("regular file");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0965")
    @Test
    @Tag("windows-only")
    @DisplayName("rejects unprivileged Windows NTFS junctions without leaking secret target contents")
    void rejectsWindowsJunctionWithoutLeaking(@TempDir Path dir) throws Exception {
        Path realSecrets = createPrivateDir(dir);
        Path secretFile = realSecrets.resolve("api-token");
        writePrivateSecret(secretFile, "valid-win-secret");

        Path junctionDir = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createNtfsJunction(
            dir.resolve("junction-secrets"),
            realSecrets
        );

        LocalFileSecretStore junctionStore = new LocalFileSecretStore(junctionDir);
        assertThatThrownBy(() -> junctionStore.resolve(SecretReference.parse("secret://file/api-token")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("NTFS junctions")
            .hasMessageNotContaining("valid-win-secret");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0966")
    @Test
    @DisplayName("rejects double-dot secret names, allows exact MAX_SECRET_BYTES, strips mixed line endings, and handles TOCTOU read I/O failure")
    void coversTraversalExactMaxSizeLineEndingsAndToctouReadFailure(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateDir(dir);
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);

        // 1. SecretReference allows dots in names, so LocalFileSecretStore must explicitly reject double-dot segments
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/a..b")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("traversal");

        // 2. Exact MAX_SECRET_BYTES boundary succeeds
        String exactMax = "S".repeat(LocalFileSecretStore.MAX_SECRET_BYTES);
        writePrivateSecret(secretDir.resolve("exact-max"), exactMax);
        assertThat(store.resolve(SecretReference.parse("secret://file/exact-max")))
            .isEqualTo(SecretValue.of(exactMax));

        // 3. Mixed trailing CR/LF and no-trailing-newline values
        writePrivateSecret(secretDir.resolve("cr-only"), "val-cr\r\r");
        assertThat(store.resolve(SecretReference.parse("secret://file/cr-only")))
            .isEqualTo(SecretValue.of("val-cr"));
        writePrivateSecret(secretDir.resolve("no-eol"), "val-plain");
        assertThat(store.resolve(SecretReference.parse("secret://file/no-eol")))
            .isEqualTo(SecretValue.of("val-plain"));

        // 4. TOCTOU race where file is replaced by a directory between verifyOwnerOnly and readBoundedUtf8
        Path swapped = secretDir.resolve("toctou-swap");
        writePrivateSecret(swapped, "ephemeral-secret");
        LocalFileSecretStore toctouStore = toctouSwappingStore(secretDir);
        assertThatThrownBy(() -> toctouStore.resolve(SecretReference.parse("secret://file/toctou-swap")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Failed to read secret file")
            .hasMessageNotContaining("ephemeral-secret");

        // 5. Cross-platform link rejection: linked ancestor directory (storeDir itself is real dir under linked parent) and linked entry inside secretDir
        Path realOuter = Files.createDirectories(dir.resolve("real-outer"));
        Path innerSecrets = createPrivateDir(realOuter);
        writePrivateSecret(innerSecrets.resolve("nested-secret"), "nested-secret-value");
        Path linkedOuter = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(dir.resolve("linked-outer"), realOuter);
        Path outsideTarget = Files.createDirectories(dir.resolve("outside-entry-target"));
        Path linkedEntry = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(secretDir.resolve("linked-entry"), outsideTarget);
        try {
            LocalFileSecretStore linkedAncestorStore = new LocalFileSecretStore(linkedOuter.resolve(innerSecrets.getFileName()));
            assertThatThrownBy(() -> linkedAncestorStore.resolve(SecretReference.parse("secret://file/nested-secret")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("not permitted")
                .hasMessageNotContaining("nested-secret-value");
            assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/linked-entry")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("not permitted");
        } finally {
            Files.deleteIfExists(linkedEntry);
            Files.deleteIfExists(linkedOuter);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0967")
    @Test
    @DisplayName("rejects UNC, mixed-slash UNC, Win32 device, and reserved device store directories before any OS I/O")
    void rejectsUncAndDeviceStoreDirsBeforeIo(@TempDir Path dir) {
        for (Path unsafeDir : List.of(
            Path.of("\\\\127.0.0.1\\share\\secrets"),
            Path.of("\\/127.0.0.1/share/secrets"),
            Path.of("/\\127.0.0.1/share/secrets"),
            Path.of("\\\\.\\pipe\\secrets"),
            Path.of("\\\\?\\UNC\\127.0.0.1\\share\\secrets"),
            dir.resolve("CON"),
            dir.resolve("nul.txt")
        )) {
            LocalFileSecretStore store = new LocalFileSecretStore(unsafeDir);
            assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/token")))
                .as("resolve for %s", unsafeDir)
                .isInstanceOf(SecretResolutionException.class)
                .hasCauseInstanceOf(UnsafeStorageException.class);
        }
    }

    private static LocalFileSecretStore policyRejectingStore(Path secretDir) {
        PrivateStorage rejectingRule = new PrivateStorage() {
            @Override
            public boolean supports(FileStore store) {
                return true;
            }

            @Override
            public void createFolder(Path folder) {
                // No-op in stub.
            }

            @Override
            public FileChannel open(Path file, Set<? extends OpenOption> options) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void verifyOwnerOnly(Path file) {
                throw new UnsafeStorageException(file.toString(), "rejected by policy");
            }
        };
        return new LocalFileSecretStore(secretDir, new PrivateStorages(List.of(rejectingRule)));
    }

    private static LocalFileSecretStore toctouSwappingStore(Path secretDir) {
        PrivateStorage swappingRule = new PrivateStorage() {
            @Override
            public boolean supports(FileStore fileStore) {
                return true;
            }

            @Override
            public void createFolder(Path folder) {
                // No-op in stub.
            }

            @Override
            public FileChannel open(Path file, Set<? extends OpenOption> options) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void verifyOwnerOnly(Path file) throws IOException {
                Files.delete(file);
                Files.createDirectory(file);
            }
        };
        return new LocalFileSecretStore(secretDir, new PrivateStorages(List.of(swappingRule)));
    }
}
