package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.TestStorage;

/**
 * Verifies shared owner-only file operations in {@link PrivateFileVault}: temp cleanup on write failure,
 * non-overwriting quarantine moves, atomic-move fallback, transient {@link AccessDeniedException} retries,
 * and unsafe folder/file rejection.
 */
class PrivateFileVaultTest {

    @Test
    @DisplayName("writePrivateTempAndReplace publishes atomically with owner-only rights and cleans temp files on failure")
    void writePrivateTempAndReplacePublishesAndCleansTemp(@TempDir Path dir) throws IOException {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path bucket = dir.resolve("ab");
        Path target = bucket.resolve("payload");

        vault.writePrivateTempAndReplace(bucket, "p1", target, "hello".getBytes(StandardCharsets.UTF_8), new SecureRandom());
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("hello");
        TestStorage.assertOwnerOnly(bucket);
        TestStorage.assertOwnerOnly(target);

        PrivateFileVault failingMove = new PrivateFileVault(
            TestStorage.rules(),
            (src, dst, opts) -> {
                throw new IOException("disk full");
            },
            d -> { },
            ms -> { }
        );
        assertThatThrownBy(() -> failingMove.writePrivateTempAndReplace(bucket, "p2", target, "world".getBytes(StandardCharsets.UTF_8), new SecureRandom()))
            .isInstanceOf(IOException.class);
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("hello");
        try (var stream = Files.list(bucket)) {
            assertThat(stream.map(p -> p.getFileName().toString()).toList()).containsExactly("payload");
        }
    }

    @Test
    @DisplayName("moveReplacingWithSync falls back from ATOMIC_MOVE, retries transient AccessDeniedException, and tolerates sync refusal")
    void moveReplacingFallsBackRetriesAndBestEffortSyncs(@TempDir Path dir) throws IOException {
        Path src = Files.writeString(dir.resolve("part"), "data", StandardCharsets.UTF_8);
        Path dst = dir.resolve("final");
        AtomicInteger attempts = new AtomicInteger();

        PrivateFileVault vault = new PrivateFileVault(
            TestStorage.rules(),
            (s, t, opts) -> {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    throw new AccessDeniedException("transient lock");
                }
                if (List.of(opts).contains(StandardCopyOption.ATOMIC_MOVE)) {
                    throw new AtomicMoveNotSupportedException(s.toString(), t.toString(), "unsupported");
                }
                Files.move(s, t, StandardCopyOption.REPLACE_EXISTING);
            },
            d -> {
                throw new UnsupportedOperationException("overlayfs");
            },
            ms -> { }
        );

        vault.moveReplacingWithSync(src, dst);
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(Files.readString(dst, StandardCharsets.UTF_8)).isEqualTo("data");
        assertThat(src).doesNotExist();
    }

    @Test
    @DisplayName("quarantineUnique avoids overwriting existing quarantined files and rejects directories in place of regular files")
    void quarantineUniquePreservesPriorEntriesAndValidatesFiles(@TempDir Path dir) throws IOException {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path qDir = dir.resolve("quarantine");
        Path first = Files.writeString(dir.resolve("f1"), "one", StandardCharsets.UTF_8);
        Path second = Files.writeString(dir.resolve("f2"), "two", StandardCharsets.UTF_8);

        Path q1 = vault.quarantineUnique(first, qDir, "same");
        Path q2 = vault.quarantineUnique(second, qDir, "same");

        assertThat(q1.getFileName().toString()).isEqualTo("same");
        assertThat(q2.getFileName().toString()).isEqualTo("same-1");
        assertThat(Files.readString(q1, StandardCharsets.UTF_8)).isEqualTo("one");
        assertThat(Files.readString(q2, StandardCharsets.UTF_8)).isEqualTo("two");

        Path notAFile = Files.createDirectory(dir.resolve("subdir"));
        assertThatThrownBy(() -> vault.requireRegularFile(notAFile)).isInstanceOf(UnsafeStorageException.class);
        assertThat(vault.deleteIfExists(q1)).isTrue();
        assertThat(vault.deleteIfExists(q1)).isFalse();
    }
}
