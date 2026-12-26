package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies shared owner-only file operations in {@link PrivateFileVault}: temp cleanup on write failure,
 * non-overwriting quarantine moves, atomic-move fallback, transient {@link AccessDeniedException} retries,
 * and unsafe folder/file rejection.
 */
@VeridgerKind("SEC")
class PrivateFileVaultTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0569")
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
            (_, _, _) -> {
                throw new IOException("disk full");
            },
            _ -> { },
            _ -> { }
        );
        assertThatThrownBy(() -> failingMove.writePrivateTempAndReplace(bucket, "p2", target, "world".getBytes(StandardCharsets.UTF_8), new SecureRandom()))
            .isInstanceOf(IOException.class);
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("hello");
        try (var stream = Files.list(bucket)) {
            assertThat(stream.map(p -> p.getFileName().toString()).toList()).containsExactly("payload");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0570")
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
            _ -> {
                throw new UnsupportedOperationException("overlayfs");
            },
            _ -> { }
        );

        vault.moveReplacingWithSync(src, dst);
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(Files.readString(dst, StandardCharsets.UTF_8)).isEqualTo("data");
        assertThat(src).doesNotExist();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0571")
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
        assertThatThrownBy(() -> vault.requireRegularFile(notAFile))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_REGULAR_FILE));
        assertThat(vault.deleteIfExists(q1)).isTrue();
        assertThat(vault.deleteIfExists(q1)).isFalse();

        // Exhausting all 10,000 quarantine attempts fails cleanly with IOException
        Path stuck = Files.writeString(dir.resolve("stuck"), "bytes", StandardCharsets.UTF_8);
        AtomicInteger attempts = new AtomicInteger();
        PrivateFileVault alwaysColliding = new PrivateFileVault(
            TestStorage.rules(),
            (_, dst, _) -> {
                attempts.incrementAndGet();
                throw new FileAlreadyExistsException(dst.toString());
            },
            _ -> { },
            _ -> { }
        );
        assertThatThrownBy(() -> alwaysColliding.quarantineUnique(stuck, qDir, "busy"))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("10000");
        assertThat(attempts.get()).isEqualTo(10_000);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0572")
    @Test
    @DisplayName("createNewOwnerOnly, readBoundedRegularFile, and storages() enforce creation exclusivity and byte bounds")
    void createNewOwnerOnlyReadBoundedAndStoragesEnforceContracts(@TempDir Path dir) throws IOException {
        PrivateStorages rules = TestStorage.rules();
        PrivateFileVault vault = new PrivateFileVault(rules);
        assertThat(vault.storages()).isSameAs(rules);
        assertThat(PrivateFileVault.defaultVault().storages()).isNotNull();

        IOException aclCause = new IOException("acl denied");
        UnsafeStorageException typedWithCause = new UnsafeStorageException("/tmp/p", UnsafeStorageException.Reason.ACCESS_CONTROL, "denied", aclCause);
        assertThat(typedWithCause.path()).isEqualTo("/tmp/p");
        assertThat(typedWithCause.reasonKind()).isEqualTo(UnsafeStorageException.Reason.ACCESS_CONTROL);
        assertThat(typedWithCause.getCause()).isSameAs(aclCause);

        Path nestedFile = dir.resolve("nested").resolve("secret.bin");
        byte[] payload = "bounded-payload".getBytes(StandardCharsets.UTF_8);
        Path created = vault.createNewOwnerOnly(nestedFile, payload);
        assertThat(created).isEqualTo(nestedFile.toAbsolutePath());
        TestStorage.assertOwnerOnly(nestedFile.getParent());
        TestStorage.assertOwnerOnly(nestedFile);

        // Existing path must be rejected with FileAlreadyExistsException without modifying contents
        assertThatThrownBy(() -> vault.createNewOwnerOnly(nestedFile, "overwrite".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(vault.readBoundedRegularFile(nestedFile, payload.length)).isEqualTo(payload);
        assertThat(vault.readBoundedRegularFileIo(nestedFile, payload.length)).isEqualTo(payload);

        // Oversized file is rejected fail-closed with typed PrivateFileVault.BoundedFileTooLargeException
        assertThatThrownBy(() -> vault.readBoundedRegularFile(nestedFile, payload.length - 1))
            .isInstanceOfSatisfying(PrivateFileVault.BoundedFileTooLargeException.class, ex -> {
                assertThat(ex.actualBytes()).isEqualTo(payload.length);
                assertThat(ex.maxBytes()).isEqualTo(payload.length - 1);
                assertThat(ex.getMessage()).contains("exceeds maximum allowed size");
            });
        assertThatThrownBy(() -> vault.readBoundedRegularFileIo(nestedFile, payload.length - 1))
            .isInstanceOf(PrivateFileVault.BoundedFileTooLargeException.class);

        // Empty file reads cleanly with maxBytes=0
        Path emptyFile = vault.createNewOwnerOnly(dir.resolve("empty.bin"), new byte[0]);
        assertThat(vault.readBoundedRegularFile(emptyFile, 0)).isEmpty();
        assertThatThrownBy(() -> vault.readBoundedRegularFile(emptyFile, -1))
            .isInstanceOf(IllegalArgumentException.class);

        // writePrivateTempAndReplace / writePrivateTempCreateNew sync target's parent directory rather than temp directory
        List<Path> syncedDirs = new ArrayList<>();
        PrivateFileVault syncRecordingVault = new PrivateFileVault(rules, Files::move, syncedDirs::add, _ -> { });
        Path tempDir = dir.resolve("tmp-stage");
        Path targetDir = Files.createDirectories(dir.resolve("target-stage"));
        syncRecordingVault.writePrivateTempAndReplace(tempDir, "r", targetDir.resolve("a.bin"), new byte[] {1}, new SecureRandom());
        syncRecordingVault.writePrivateTempCreateNew(tempDir, "n", targetDir.resolve("b.bin"), new byte[] {2}, new SecureRandom());
        assertThat(syncedDirs).containsExactly(targetDir.toAbsolutePath().normalize(), targetDir.toAbsolutePath().normalize());

        // Missing file and directory rejected as UnsafeStorageException (and translated to IOException by *Io)
        Path missing = dir.resolve("missing.bin");
        assertThatThrownBy(() -> vault.readBoundedRegularFile(missing, 64))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_REGULAR_FILE));
        assertThatThrownBy(() -> vault.readBoundedRegularFileIo(missing, 64))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
        assertThatThrownBy(() -> vault.readBoundedRegularFile(nestedFile.getParent(), 64))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_REGULAR_FILE));

        // Directory check accepts missing/real folders and translates regular-file collision to IOException
        vault.requireDirectoryNonLinkIo(dir.resolve("not-yet-created"));
        vault.requireDirectoryNonLinkIo(nestedFile.getParent());
        assertThatThrownBy(() -> vault.requireDirectoryNonLink(nestedFile))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_DIRECTORY));
        assertThatThrownBy(() -> vault.requireDirectoryNonLinkIo(nestedFile))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0573")
    @Test
    @DisplayName("createPrivateFolderIo and openPrivateIo translate storage policy refusals to IOException and transient retry rethrows after max attempts")
    void ioWrappersTranslateUnsafeStorageAndRetryExhaustionRethrows(@TempDir Path dir) throws IOException {
        PrivateFileVault noRules = new PrivateFileVault(new PrivateStorages(List.of()));
        assertThatThrownBy(() -> noRules.createPrivateFolderIo(dir.resolve("blocked-dir")))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
        assertThatThrownBy(() -> {
            try (FileChannel opened = noRules.openPrivateIo(dir.resolve("blocked-file"), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                throw new AssertionError("Expected IOException for unruled storage" + ", got " + opened);
            }
        })
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);

        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path folder = dir.resolve("private-io");
        vault.createPrivateFolderIo(folder);
        TestStorage.assertOwnerOnly(folder);

        Path opened = folder.resolve("item.bin");
        try (FileChannel ch = vault.openPrivateIo(opened, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, "ok");
        }
        assertThat(Files.readString(opened, StandardCharsets.UTF_8)).isEqualTo("ok");
        assertThatThrownBy(() -> vault.requireDirectoryNonLinkIo(opened))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);

        List<Long> delays = new ArrayList<>();
        PrivateFileVault retrying = new PrivateFileVault(TestStorage.rules(), Files::move, _ -> { }, delays::add);
        assertThatThrownBy(() -> retrying.moveWithTransientRetry(() -> {
            throw new AccessDeniedException("locked");
        })).isInstanceOf(AccessDeniedException.class);
        assertThat(delays).containsExactly(10L, 20L, 40L, 80L);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0574")
    @Test
    @DisplayName("Rejects directory links and ancestor links (NTFS junction on Windows, symlink on POSIX) across vault validation and bounded reads")
    void rejectsDirectoryLinksAndAncestorLinksAcrossVaultChecks(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path realTarget = Files.createDirectories(dir.resolve("real-dir"));
        Path realFile = Files.writeString(realTarget.resolve("data.txt"), "secret", StandardCharsets.UTF_8);
        Path linkedDir = createDirectoryLink(dir.resolve("linked-dir"), realTarget);
        try {
            Path fileThroughLink = linkedDir.resolve("data.txt");
            assertThatThrownBy(() -> PrivateFileVault.requireNoLinkOrReparseInChain(linkedDir))
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
            assertThatThrownBy(() -> PrivateFileVault.requireNotLinkOrReparse(linkedDir))
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
            assertThatThrownBy(() -> vault.requireDirectoryNonLink(linkedDir))
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
            assertThatThrownBy(() -> vault.requireDirectoryNonLinkIo(linkedDir))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> vault.requireRegularNonLink(fileThroughLink))
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
            assertThatThrownBy(() -> vault.readBoundedRegularFile(fileThroughLink, 1024))
                .isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> vault.readBoundedRegularFileIo(fileThroughLink, 1024))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(UnsafeStorageException.class);
            assertThat(Files.readString(realFile, StandardCharsets.UTF_8)).isEqualTo("secret");
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0575")
    @Test
    @DisplayName("ensureDirectory rejects regular-file ancestors and creates nested owner-only directories step-by-step")
    void ensureDirectoryRejectsRegularFileAncestorsAndCreatesNestedFolders(@TempDir Path dir) throws IOException {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path regular = Files.writeString(dir.resolve("blocker.txt"), "not-a-dir", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> vault.ensureDirectory(regular))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_DIRECTORY));
        assertThatThrownBy(() -> vault.ensureDirectory(regular.resolve("child")))
            .isInstanceOfSatisfying(UnsafeStorageException.class,
                ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_DIRECTORY));

        Path nested = dir.resolve("level-one").resolve("level-two");
        assertThat(vault.ensureDirectory(nested)).isEqualTo(nested);
        TestStorage.assertOwnerOnly(dir.resolve("level-one"));
        TestStorage.assertOwnerOnly(nested);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0576")
    @Test
    @Tag("windows-only")
    @DisplayName("ensureDirectory refuses Windows NTFS junction ancestors before creating any child folder inside the external target")
    void ensureDirectoryRefusesNtfsJunctionWithoutSideEffects(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path externalTarget = Files.createDirectories(dir.resolve("external-target"));
        Path junction = TestStorage.createNtfsJunction(dir.resolve("junction-ancestor"), externalTarget);
        try {
            assertThatThrownBy(() -> vault.ensureDirectory(junction.resolve("child")))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.exists(externalTarget.resolve("child"), LinkOption.NOFOLLOW_LINKS)).isFalse();

            assertThatThrownBy(() -> vault.ensureDirectory(junction.resolve("deep").resolve("grandchild")))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.exists(externalTarget.resolve("deep"), LinkOption.NOFOLLOW_LINKS)).isFalse();

            assertThatThrownBy(() -> vault.createPrivateFolderIo(junction.resolve("via-io")))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(UnsafeStorageException.class);
            assertThat(Files.exists(externalTarget.resolve("via-io"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0577")
    @Test
    @Tag("fs-links")
    @DisplayName("ensureDirectory refuses POSIX symbolic-link ancestors before creating any child folder inside the external target")
    void ensureDirectoryRefusesSymlinkWithoutSideEffects(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path externalTarget = Files.createDirectories(dir.resolve("external-target"));
        Path symlink = Files.createSymbolicLink(dir.resolve("symlink-ancestor"), externalTarget);
        try {
            assertThatThrownBy(() -> vault.ensureDirectory(symlink.resolve("child")))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.exists(externalTarget.resolve("child"), LinkOption.NOFOLLOW_LINKS)).isFalse();

            assertThatThrownBy(() -> vault.ensureDirectory(symlink.resolve("deep").resolve("grandchild")))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.exists(externalTarget.resolve("deep"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            Files.deleteIfExists(symlink);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0578")
    @Test
    @DisplayName("rejects Windows UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device paths before any OS I/O")
    void rejectsUncMixedSlashAndDevicePathsBeforeIo(@TempDir Path dir) {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        for (String unsafeRaw : List.of(
            "\\\\127.0.0.1\\share\\opermand",
            "//127.0.0.1/share/opermand",
            "\\/127.0.0.1/share/opermand",
            "/\\127.0.0.1/share/opermand",
            "\\\\.\\pipe\\opermand",
            "\\\\?\\UNC\\127.0.0.1\\share\\opermand",
            "\\\\?\\C:\\temp\\opermand",
            "C:relative\\path",
            "C:",
            "C:\\temp\\CON",
            "C:\\temp\\nul.txt",
            "/tmp/COM1/sub",
            "/tmp/LPT9.log",
            "C:\\tmp\\CON:stream",
            "C:\\tmp\\NUL:foo",
            "C:\\tmp\\COM1:bar",
            "C:\\tmp\\COM1 :x",
            "/tmp/LPT1.txt:ads",
            "/tmp/AUX . :stream",
            "/tmp/PRN   :data",
            "/tmp/CON   ",
            "\\??\\C:\\temp\\opermand",
            "C:\\temp\\CONIN$",
            "/tmp/CONOUT$.txt",
            "/tmp/safe\0name",
            "C:\\temp\\a\0b"
        )) {
            assertThat(PrivateFileVault.isUncOrDevicePath(unsafeRaw)).as("raw=%s", unsafeRaw).isTrue();
            assertThatThrownBy(() -> PrivateFileVault.requireLocalPath(unsafeRaw))
                .as("requireLocalPath(String) for %s", unsafeRaw)
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.UNSAFE_PATH));
        }
        assertThat(new UnsafeStorageException("p", "legacy").reasonKind()).isEqualTo(UnsafeStorageException.Reason.OTHER);
        assertThat(new UnsafeStorageException("p", "legacy", new IOException("cause")).reasonKind()).isEqualTo(UnsafeStorageException.Reason.OTHER);
        assertThat(PrivateFileVault.isUncOrDevicePath(dir.toString())).isFalse();
        assertThat(PrivateFileVault.isUncOrDevicePath("/tmp/console/common")).isFalse();
        assertThat(PrivateFileVault.isUncOrDevicePath("/tmp/backup:2026")).isFalse();
        assertThat(PrivateFileVault.isUncOrDevicePath("C:\\temp\\console:stream")).isFalse();
        assertThat(PrivateFileVault.isUncOrDevicePath("/tmp/.hidden")).isFalse();
        assertThat(PrivateFileVault.isUncOrDevicePath("/tmp/   :ads")).isFalse();

        for (Path unsafePath : List.of(
            Path.of("\\\\127.0.0.1\\share\\opermand"),
            Path.of("\\\\.\\pipe\\opermand"),
            Path.of("\\\\?\\UNC\\127.0.0.1\\share\\opermand"),
            dir.resolve("CON"),
            dir.resolve("nul.txt")
        )) {
            assertThatThrownBy(() -> PrivateFileVault.requireLocalPath(unsafePath)).isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> PrivateFileVault.requireNoLinkOrReparseInChain(unsafePath)).isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> vault.ensureDirectory(unsafePath)).isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> vault.exists(unsafePath)).isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> vault.readBoundedRegularFile(unsafePath, 1024)).isInstanceOf(UnsafeStorageException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0579")
    @Test
    @DisplayName("openPrivate and requireRegularFile reject directory links without following or modifying targets")
    void openPrivateAndRequireRegularFileRejectDirectoryLinks(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path externalDir = Files.createDirectories(dir.resolve("external"));
        Path externalFile = Files.writeString(externalDir.resolve("payload"), "original", StandardCharsets.UTF_8);
        Path linkedDir = createDirectoryLink(dir.resolve("linked"), externalDir);
        try {
            assertThatThrownBy(() -> vault.requireRegularFile(linkedDir.resolve("payload")))
                .isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> {
                try (FileChannel opened = vault.openPrivate(
                    linkedDir,
                    linkedDir.resolve("payload"),
                    Set.of(StandardOpenOption.WRITE),
                    Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
                )) {
                    throw new AssertionError("Expected UnsafeStorageException for linked dir" + ", got " + opened);
                }
            }).isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.readString(externalFile, StandardCharsets.UTF_8)).isEqualTo("original");
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0580")
    @Test
    @Tag("fs-links")
    @DisplayName("openPrivate and requireRegularFile reject file symbolic links without truncating or overwriting target")
    void openPrivateRejectsFileSymlink(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path folder = vault.ensureDirectory(dir.resolve("vault"));
        Path external = Files.writeString(dir.resolve("outside.txt"), "keep-me", StandardCharsets.UTF_8);
        Path symlink = Files.createSymbolicLink(folder.resolve("entry"), external);
        try {
            assertThatThrownBy(() -> vault.requireRegularFile(symlink))
                .isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> {
                try (FileChannel opened = vault.openPrivate(
                    folder,
                    symlink,
                    Set.of(StandardOpenOption.WRITE),
                    Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
                )) {
                    throw new AssertionError("Expected UnsafeStorageException for symlink" + ", got " + opened);
                }
            }).isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.readString(external, StandardCharsets.UTF_8)).isEqualTo("keep-me");
        } finally {
            Files.deleteIfExists(symlink);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0581")
    @Test
    @DisplayName("rejects unnormalized parent traversal through directory links before lexical normalization collapses segments")
    void rejectsParentTraversalThroughDirectoryLinks(@TempDir Path dir) throws Exception {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path base = Files.createDirectories(dir.resolve("base"));
        Path nestedA = Files.createDirectories(base.resolve("a").resolve("b"));
        assertThat(Files.isDirectory(nestedA)).isTrue();
        Path benign = Files.writeString(base.resolve("benign.txt"), "safe-content", StandardCharsets.UTF_8);
        Path externalDir = Files.createDirectories(dir.resolve("external"));
        Path linked = createDirectoryLink(base.resolve("linked"), externalDir);
        try {
            List<Path> traversalPaths = List.of(
                base.resolve("linked").resolve("..").resolve("benign.txt"),
                base.resolve("a").resolve("b").resolve("..").resolve("..").resolve("linked").resolve("..").resolve("benign.txt"),
                base.resolve("missing").resolve("..").resolve("linked").resolve("..").resolve("benign.txt")
            );
            for (Path candidate : traversalPaths) {
                assertThatThrownBy(() -> PrivateFileVault.requireNoLinkOrReparseInChain(candidate))
                    .as("requireNoLinkOrReparseInChain(%s)", candidate)
                    .isInstanceOfSatisfying(UnsafeStorageException.class,
                        ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
                assertThatThrownBy(() -> vault.readBoundedRegularFile(candidate, 1024))
                    .as("readBoundedRegularFile(%s)", candidate)
                    .isInstanceOf(UnsafeStorageException.class);
                assertThatThrownBy(() -> vault.deleteIfExists(candidate))
                    .as("deleteIfExists(%s)", candidate)
                    .isInstanceOf(UnsafeStorageException.class);
                assertThatThrownBy(() -> vault.writePrivateTempAndReplace(base, "trav", candidate,
                    "overwrite".getBytes(StandardCharsets.UTF_8), new java.security.SecureRandom()))
                    .as("writePrivateTempAndReplace(%s)", candidate)
                    .isInstanceOf(UnsafeStorageException.class);
            }
            Path traversalDir = base.resolve("linked").resolve("..").resolve("sub");
            assertThatThrownBy(() -> vault.ensureDirectory(traversalDir))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.readString(benign, StandardCharsets.UTF_8)).isEqualTo("safe-content");
        } finally {
            Files.deleteIfExists(linked);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0582")
    @Test
    @DisplayName("validates safe unnormalized dot/parent paths, propagates openPrivate I/O errors, tolerates temp cleanup failure, and translates IO wrappers")
    void validatesSafeUnnormalizedPathsOpenPrivateErrorsTempCleanupAndIoWrappers(@TempDir Path dir) throws IOException {
        PrivateFileVault vault = new PrivateFileVault(TestStorage.rules());
        Path sub = Files.createDirectories(dir.resolve("sub"));
        Path target = Files.writeString(sub.resolve("safe.txt"), "ok", StandardCharsets.UTF_8);

        // 1. Safe unnormalized paths with '.', '..', and root-clamped '..' validate cleanly and return normalized path
        Path dotAndParent = dir.resolve("sub").resolve(".").resolve("..").resolve("sub").resolve("safe.txt");
        assertThat(PrivateFileVault.validateNoLinkOrReparseInChain(dotAndParent))
            .isEqualTo(target.toAbsolutePath().normalize());
        Path rootClamped = dir.getRoot().resolve("..").resolve(dir.getRoot().relativize(target));
        assertThat(PrivateFileVault.validateNoLinkOrReparseInChain(rootClamped))
            .isEqualTo(target.toAbsolutePath().normalize());

        // 2. openPrivate opens existing regular file with existingOptions and propagates non-existence I/O failures
        Path existingDir = vault.ensureDirectory(dir.resolve("open-existing"));
        Path existingFile = existingDir.resolve("entry.bin");
        try (FileChannel created = vault.openPrivate(existingDir, existingFile, Set.of(StandardOpenOption.WRITE), Set.of(StandardOpenOption.WRITE))) {
            writeFully(created, "first");
        }
        try (FileChannel reopened = vault.openPrivate(existingDir, existingFile, Set.of(StandardOpenOption.WRITE),
            Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
            writeFully(reopened, "second");
        }
        assertThat(Files.readString(existingFile, StandardCharsets.UTF_8)).isEqualTo("second");

        PrivateFileVault failingOpenVault = createFailingOpenVault();
        assertThatThrownBy(() -> {
            try (FileChannel opened = failingOpenVault.openPrivate(
                existingDir,
                existingDir.resolve("never-created.bin"),
                Set.of(StandardOpenOption.WRITE),
                Set.of(StandardOpenOption.WRITE)
            )) {
                throw new AssertionError("Expected simulated open failure" + ", got " + opened);
            }
        }).isInstanceOf(IOException.class).hasMessage("simulated open failure");

        // 3. Temp cleanup failure during writePrivateTempAndReplace and writePrivateTempCreateNew does not mask primary IOException
        List<Path> blockedTemps = new ArrayList<>();
        PrivateFileVault failingCleanupVault = new PrivateFileVault(
            TestStorage.rules(),
            (src, _, _) -> {
                Files.delete(src);
                Files.createDirectory(src);
                Files.writeString(src.resolve("blocker"), "keep", StandardCharsets.UTF_8);
                blockedTemps.add(src);
                throw new IOException("simulated move failure");
            },
            _ -> { },
            _ -> { }
        );
        try {
            assertThatThrownBy(() -> failingCleanupVault.writePrivateTempAndReplace(
                existingDir, "rep", existingDir.resolve("out-rep.bin"), "x".getBytes(StandardCharsets.UTF_8), new SecureRandom()
            )).isInstanceOf(IOException.class).hasMessage("simulated move failure");

            assertThatThrownBy(() -> failingCleanupVault.writePrivateTempCreateNew(
                existingDir, "new", existingDir.resolve("out-new.bin"), "x".getBytes(StandardCharsets.UTF_8), new SecureRandom()
            )).isInstanceOf(IOException.class).hasMessage("simulated move failure");
        } finally {
            for (Path blocked : blockedTemps) {
                Files.deleteIfExists(blocked.resolve("blocker"));
                Files.deleteIfExists(blocked);
            }
        }

        // 4. IO wrapper translations and helpers (requireLocalPathIo, validateNoLinkOrReparseInChainIo, requireRegularNonLinkIo, openChannel, usableBytes)
        vault.requireLocalPathIo(target);
        assertThatThrownBy(() -> vault.requireLocalPathIo(Path.of("\\\\127.0.0.1\\share\\file")))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
        assertThat(vault.validateNoLinkOrReparseInChainIo(target)).isEqualTo(target.toAbsolutePath().normalize());
        assertThatThrownBy(() -> vault.validateNoLinkOrReparseInChainIo(dir.resolve("CON")))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
        vault.requireRegularNonLinkIo(target);
        assertThatThrownBy(() -> vault.requireRegularNonLinkIo(sub))
            .isInstanceOf(IOException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
        try (FileChannel ch = vault.openChannel(existingDir.resolve("channel.bin"), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, "chan");
        }
        assertThat(vault.usableBytes(existingDir)).isPositive();
    }

    private static void writeFully(FileChannel channel, String text) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        while (buffer.hasRemaining()) {
            assertThat(channel.write(buffer)).isPositive();
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.store.TestStorage.createDirectoryLink(link, target);
    }

    private static PrivateFileVault createFailingOpenVault() {
        PrivateStorages realRules = TestStorage.rules();
        PrivateStorages failingOpenRules = new PrivateStorages(List.of(new io.github.jaeseongs95.opermand.app.storage.PrivateStorage() {
            @Override
            public boolean supports(java.nio.file.FileStore store) {
                return true;
            }

            @Override
            public void createFolder(Path folder) throws IOException {
                realRules.createFolder(folder);
            }

            @Override
            public FileChannel open(Path file, Set<? extends java.nio.file.OpenOption> options) throws IOException {
                throw new IOException("simulated open failure");
            }

            @Override
            public void verifyOwnerOnly(Path file) throws IOException {
                realRules.requireOwnerOnlyFile(file);
            }
        }));
        return new PrivateFileVault(failingOpenRules);
    }
}
