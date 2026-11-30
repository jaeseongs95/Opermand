package io.github.jaeseongs95.opermand.server.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;

class LocalFileSecretStoreTest {

    @Test
    @DisplayName("S4-RK-04: resolves secret://file/<name> from BRIDGE_SECRET_STORE_DIR and strips trailing line endings")
    void resolvesSecretAndStripsTrailingNewlines(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ssh-pass"), "s3cr3t-pass\r\n", StandardCharsets.UTF_8);
        LocalFileSecretStore store = new LocalFileSecretStore(dir);

        assertThat(store.provider()).isEqualTo("file");
        assertThat(store.resolve(SecretReference.parse("secret://file/ssh-pass")))
            .isEqualTo(SecretValue.of("s3cr3t-pass"));
    }

    @Test
    @DisplayName("S4-RK-04: rejects unconfigured dir, wrong provider, missing file, directory entry, empty file, and symlinks when supported")
    void rejectsInvalidEntriesWithoutLeakingValues(@TempDir Path dir) throws Exception {
        LocalFileSecretStore unconfigured = new LocalFileSecretStore(null);
        assertThatThrownBy(() -> unconfigured.resolve(SecretReference.parse("secret://file/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("BRIDGE_SECRET_STORE_DIR");

        LocalFileSecretStore store = new LocalFileSecretStore(dir);
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://vault/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("Expected provider 'file'");

        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/missing")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("not found");

        Files.createDirectory(dir.resolve("subdir"));
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/subdir")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("not a regular file");

        Files.writeString(dir.resolve("empty"), "\r\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/empty")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("empty");

        LocalFileSecretStore missingDirStore = new LocalFileSecretStore(dir.resolve("no-such-dir"));
        assertThatThrownBy(() -> missingDirStore.resolve(SecretReference.parse("secret://file/a")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("does not exist");

        // Verify symlink rejection whenever the host OS permits symlink creation (without skipping the test on restricted Windows accounts)
        Path outside = Files.writeString(dir.resolve("real-target"), "outside-secret", StandardCharsets.UTF_8);
        Path link = dir.resolve("linked-secret");
        boolean linkCreated = false;
        try {
            Files.createSymbolicLink(link, outside);
            linkCreated = true;
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            // Host account lacks SeCreateSymbolicLinkPrivilege on Windows; skip only the OS-dependent symlink assertion
        }
        if (linkCreated) {
            assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/linked-secret")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("Symbolic links")
                .hasMessageNotContaining("outside-secret");
        }
    }
}
