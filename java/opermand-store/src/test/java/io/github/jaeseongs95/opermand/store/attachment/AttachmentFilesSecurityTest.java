package io.github.jaeseongs95.opermand.store.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies {@link AttachmentFiles} refuses linked roots and ancestors (NTFS junctions on Windows, symlinks on POSIX)
 * without traversing external targets.
 */
@VeridgerKind("SEC")
class AttachmentFilesSecurityTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0506")
    @Test
    @DisplayName("storedFilesOlderThan refuses linked attachments root without enumerating files inside external target")
    void storedFilesOlderThanRefusesLinkedRoot(@TempDir Path dir) throws Exception {
        Path externalTarget = Files.createDirectories(dir.resolve("external-attachments"));
        String idHex = "ab" + "0".repeat(46);
        Path bucket = Files.createDirectories(externalTarget.resolve("ab"));
        Files.writeString(bucket.resolve(idHex), "external-payload", StandardCharsets.UTF_8);

        Path linkedRoot = createDirectoryLink(dir.resolve("attachments"), externalTarget);
        try {
            StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"), linkedRoot, dir.resolve("keyring"));
            AttachmentFiles files = new AttachmentFiles(roots, TestStorage.rules(), new SecureRandom());

            assertThatThrownBy(() -> files.storedFilesOlderThan(Instant.parse("2099-01-01T00:00:00Z")))
                .isInstanceOf(UnsafeStorageException.class);
        } finally {
            Files.deleteIfExists(linkedRoot);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0507")
    @Test
    @DisplayName("storedFilesOlderThan skips linked bucket directory inside a real attachments root without enumerating external files")
    void storedFilesOlderThanSkipsLinkedBucket(@TempDir Path dir) throws Exception {
        Path externalBucket = Files.createDirectories(dir.resolve("external-bucket"));
        String idHex = "cd" + "1".repeat(46);
        Files.writeString(externalBucket.resolve(idHex), "external-bucket-payload", StandardCharsets.UTF_8);

        Path realRoot = Files.createDirectories(dir.resolve("attachments"));
        Path linkedBucket = createDirectoryLink(realRoot.resolve("cd"), externalBucket);
        try {
            StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"), realRoot, dir.resolve("keyring"));
            AttachmentFiles files = new AttachmentFiles(roots, TestStorage.rules(), new SecureRandom());

            assertThat(files.storedFilesOlderThan(Instant.parse("2099-01-01T00:00:00Z")))
                .doesNotContain(new AttachmentId(idHex))
                .isEmpty();
        } finally {
            Files.deleteIfExists(linkedBucket);
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.store.TestStorage.createDirectoryLink(link, target);
    }
}
