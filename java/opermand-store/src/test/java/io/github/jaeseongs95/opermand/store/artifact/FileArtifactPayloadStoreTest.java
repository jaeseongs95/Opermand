package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.storage.PayloadWrite;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactIdGenerator;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The file store on a real folder (JUnit's {@code @TempDir}), no Spring. Whether the folder's file store has POSIX permissions, symbolic links or hard-link counts
 * is asked of the file store (never of the operating system's name); a case that is about one of them runs only where the file store has it, and says so.
 */
@VeridgerKind("INT")
class FileArtifactPayloadStoreTest {

    private static final Logger LOG = LoggerFactory.getLogger(FileArtifactPayloadStoreTest.class);
    private static final String UNIX_VIEW = "unix";
    private static final String POSIX_VIEW = "posix";

    private final ArtifactIdGenerator ids = new ArtifactIdGenerator(new SecureRandom());
    private final ArtifactFixtures fixtures = new ArtifactFixtures();

    @VeridgerCase("SSH_PORTAL-TC-INT-0571")
    @Test
    @DisplayName("an append writes at the end; an unacknowledged tail is cut back by truncate; a wrong offset, an oversize chunk and a truncate past the end are refused; the file ends up byte for byte the original")
    void aTailIsCutBackAndTheFileIsTheOriginal(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        int chunk = ArtifactLimits.CHUNK_BYTES;
        byte[] first = fixtures.bytes(chunk, 0x97);
        byte[] tail = {0, (byte) 0xff, 0x0a};
        byte[] crashTail = "unacknowledged crash tail".getBytes(StandardCharsets.UTF_8);

        assertThat(store.append(id, 0, first)).isEqualTo(new PayloadWrite(chunk));
        assertThat(store.append(id, chunk, crashTail).storedBytes()).isEqualTo(chunk + crashTail.length);
        store.truncate(id, chunk);
        assertThat(store.length(id)).isEqualTo(chunk);

        assertRefused(() -> store.append(id, chunk + 1, tail), ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
        assertRefused(() -> store.append(id, chunk, fixtures.bytes(chunk + 1, 1)), ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        assertRefused(() -> store.append(id, chunk, new byte[0]), ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        assertRefused(() -> store.truncate(id, chunk + 10L), ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);

        assertThat(store.append(id, chunk, tail).storedBytes()).isEqualTo(chunk + 3L);
        byte[] expected = new byte[chunk + 3];
        System.arraycopy(first, 0, expected, 0, chunk);
        System.arraycopy(tail, 0, expected, chunk, 3);
        assertThat(read(store, id)).isEqualTo(expected);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0572")
    @Test
    @DisplayName("S2-DB-09 (file half): when append returns, every byte is already in the file that another reader sees, so the metadata commit that follows can only be behind the bytes")
    void theBytesAreInTheFileWhenAppendReturns(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        byte[] data = fixtures.bytes(1000, 0x41);

        PayloadWrite written = store.append(id, 0, data);

        assertThat(written.storedBytes()).isEqualTo(1000);
        byte[] rawOnDisk = Files.readAllBytes(dir.resolve("artifacts").resolve(id.value()));
        assertThat(new String(rawOnDisk, 0, 4, StandardCharsets.UTF_8)).isEqualTo("PAE1");
        assertThat(rawOnDisk.length).isGreaterThan(data.length);
        assertThat(read(storeIn(dir), id)).isEqualTo(data);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0573")
    @Test
    @DisplayName("binary bytes with CR, LF and a byte over 127 are stored and read back unchanged, and the open read reports its size")
    void binaryBytesRoundTrip(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        byte[] bytes = {0, (byte) 255, 13, 10, (byte) 128};

        store.append(id, 0, bytes);

        try (PayloadRead read = store.open(id)) {
            assertThat(read.size()).isEqualTo(5);
            assertThat(Channels.newInputStream(read.channel()).readAllBytes()).isEqualTo(bytes);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0574")
    @Test
    @DisplayName("a missing file is NOT_FOUND for length and open, delete of a missing file is a no-op, and an append at an offset past zero does not create a file")
    void missingFilesAreAnswered(@TempDir Path dir) {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();

        assertRefused(() -> store.length(id), ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        assertRefused(() -> {
            try (PayloadRead opened = store.open(id)) {
                throw new AssertionError("expected open() to fail" + ", got " + opened);
            }
        }, ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        assertRefused(() -> store.truncate(id, 0), ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        assertRefused(() -> store.quarantine(id), ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        assertRefused(() -> store.append(id, 5, new byte[] {1}), ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
        store.delete(id);
        store.delete(id);
        assertThat(store.stored()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0575")
    @Test
    @DisplayName("the root folder is created when it is not there, as a folder (not a link), empty, private to the owner where the file store has POSIX permissions")
    void theRootIsPreparedPrivately(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        Path root = dir.resolve("artifacts");
        assertThat(root).doesNotExist();

        assertThat(store.stored()).isEmpty();
        assertThat(store.usable().usableBytes()).isPositive();

        assertThat(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.isSymbolicLink(root)).isFalse();
        try (Stream<Path> entries = Files.list(root)) {
            assertThat(entries.toList()).isEmpty();
        }
        ArtifactId id = ids.next();
        store.append(id, 0, new byte[] {1, 2, 3, 4});
        TestStorage.assertOwnerOnly(root);
        TestStorage.assertOwnerOnly(root.resolve(id.value()));
        if (Files.getFileStore(root).supportsFileAttributeView(POSIX_VIEW)) {
            assertThat(Files.getPosixFilePermissions(root)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
            assertThat(Files.getPosixFilePermissions(root.resolve(id.value()))).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0576")
    @Test
    @DisplayName("a plain file where the root folder should be is refused and its content is kept")
    void aPlainFileAsRootIsRefused(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("artifacts");
        Files.writeString(root, "keep", StandardCharsets.UTF_8);
        FileArtifactPayloadStore store = storeIn(dir);

        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.append(ids.next(), 0, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);

        assertThat(Files.readString(root, StandardCharsets.UTF_8)).isEqualTo("keep");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0577")
    @Test
    @Tag("fs-links")
    @DisplayName("a symbolic link as the root folder is refused with ARTIFACT_STORAGE_UNSAFE without touching the target (runs where the file store allows symbolic links)")
    void aSymbolicLinkAsRootIsRefused(@TempDir Path dir) throws IOException {
        Path real = Files.createDirectory(dir.resolve("real"));
        Path sentinel = Files.writeString(real.resolve("keep.txt"), "untouched", StandardCharsets.UTF_8);
        Path root = dir.resolve("artifacts");
        TestStorage.requireAbility("links", canLink(dir, root, real), "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();

        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.append(id, 0, new byte[] {1, 2}), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertThat(Files.isSymbolicLink(root)).isTrue();
        assertThat(Files.readString(sentinel, StandardCharsets.UTF_8)).isEqualTo("untouched");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0578")
    @Test
    @Tag("fs-links")
    @DisplayName("a symbolic link in place of a payload is refused by read/write/list operations without touching the target, and delete removes only the link (runs where the file store allows symbolic links)")
    void aSymbolicLinkPayloadIsRefused(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        store.append(id, 0, new byte[] {9, 9, 9});
        Path link = dir.resolve("artifacts").resolve(id.value());
        Path target = dir.resolve("target.bin");
        Files.move(link, target);
        byte[] before = Files.readAllBytes(target);
        TestStorage.requireAbility("links", canLink(dir, link, target), "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");

        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.length(id), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> read(store, id), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.append(id, 3, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.truncate(id, 2), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readAllBytes(target)).isEqualTo(before);

        store.delete(id);
        assertThat(Files.exists(link, LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(Files.readAllBytes(target)).isEqualTo(before);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0579")
    @Test
    @DisplayName("a payload with a second hard link is used as it is; deleting it removes the name only")
    void aHardLinkedPayloadIsUsed(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        byte[] evidence = fixtures.bytes(48, 'c');
        ArtifactId id = new ArtifactId("c".repeat(48));
        store.append(id, 0, evidence);
        Path link = dir.resolve("artifacts").resolve(id.value());
        Path original = dir.resolve("evidence.bin");
        Files.move(link, original);
        Files.createLink(link, original);

        assertThat(store.stored()).containsExactly(id);
        assertThat(read(store, id)).isEqualTo(evidence);
        long sizeBeforeAppend = Files.size(original);
        assertThat(store.append(id, 48, new byte[] {1}).storedBytes()).isEqualTo(49);
        assertThat(Files.size(original)).as("both names are one file").isEqualTo(sizeBeforeAppend + 1);

        store.delete(id);
        assertThat(Files.size(original)).isEqualTo(sizeBeforeAppend + 1);
        assertThat(store.stored()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0580")
    @Test
    @DisplayName("a folder in place of a payload and a symbolic link whose target is missing are refused by every operation with ARTIFACT_STORAGE_UNSAFE and are left as they are")
    void whatIsNotARegularFileIsRefused(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        store.stored();
        Path artifacts = dir.resolve("artifacts");
        ArtifactId folderId = ids.next();
        Files.createDirectory(artifacts.resolve(folderId.value()));

        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> {
            try (PayloadRead opened = store.open(folderId)) {
                throw new AssertionError("expected open() to fail" + ", got " + opened);
            }
        }, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.length(folderId), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.append(folderId, 0, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.truncate(folderId, 0), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertThat(artifacts.resolve(folderId.value())).isDirectory();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0581")
    @Test
    @Tag("fs-links")
    @DisplayName("a symbolic link whose target is missing is not a regular file: it is refused with ARTIFACT_STORAGE_UNSAFE and stays a link (runs where the file store allows symbolic links)")
    void aDanglingLinkIsRefused(@TempDir Path dir) {
        FileArtifactPayloadStore store = storeIn(dir);
        store.stored();
        ArtifactId id = ids.next();
        Path dangling = dir.resolve("artifacts").resolve(id.value());
        TestStorage.requireAbility("links", canLink(dir, dangling, dir.resolve("no-such-target.bin")),
            "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");

        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> store.length(id), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertThat(Files.isSymbolicLink(dangling)).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0582")
    @Test
    @DisplayName("a payload and a root folder that others can use are used as they are, and no right is changed")
    void widePayloadsAreUsed(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        store.append(id, 0, new byte[] {1});
        Path root = dir.resolve("artifacts");
        Path file = root.resolve(id.value());
        TestStorage.openUp(root);
        TestStorage.openUp(file);

        assertThat(store.append(id, 1, new byte[] {2}).storedBytes()).isEqualTo(2);
        assertThat(read(store, id)).isEqualTo(new byte[] {1, 2});
        assertThat(store.stored()).containsExactly(id);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0583")
    @Test
    @DisplayName("a payload without metadata is moved to the orphans folder with every byte; a second one of the same id gets its own name; delete never touches the orphans")
    void aQuarantinedPayloadKeepsItsBytes(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = new ArtifactId("f".repeat(48));
        byte[] legacy = fixtures.bytes(48, 'f');
        Path orphans = dir.resolve("artifacts").resolve("orphans");

        store.append(id, 0, legacy);
        byte[] rawLegacy = Files.readAllBytes(dir.resolve("artifacts").resolve(id.value()));
        store.quarantine(id);

        assertThat(store.stored()).isEmpty();
        assertThat(Files.readAllBytes(orphans.resolve(id.value()))).isEqualTo(rawLegacy);

        byte[] second = fixtures.bytes(10, 'g');
        store.append(id, 0, second);
        byte[] rawSecond = Files.readAllBytes(dir.resolve("artifacts").resolve(id.value()));
        store.quarantine(id);
        store.delete(id);
        assertThat(Files.readAllBytes(orphans.resolve(id.value()))).isEqualTo(rawLegacy);
        assertThat(Files.readAllBytes(orphans.resolve(id.value() + "-1"))).isEqualTo(rawSecond);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0584")
    @Test
    @DisplayName("(file half): quarantined bytes keep their content and their modification time through every later operation of the store")
    void quarantinedBytesAreNotRewritten(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId orphan = ids.next();
        ArtifactId other = ids.next();
        store.append(orphan, 0, new byte[] {1});
        store.quarantine(orphan);
        Path kept = dir.resolve("artifacts").resolve("orphans").resolve(orphan.value());
        byte[] before = Files.readAllBytes(kept);
        var modified = Files.getLastModifiedTime(kept);

        store.append(other, 0, new byte[] {2, 3});
        store.truncate(other, 1);
        store.stored();
        store.delete(other);
        store.usable();

        assertThat(Files.readAllBytes(kept)).isEqualTo(before);
        assertThat(Files.getLastModifiedTime(kept)).isEqualTo(modified);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0585")
    @Test
    @DisplayName("(file half): after appends, a quarantine and a delete, the folder holds regular files only (no link), each with one name and, where POSIX permissions exist, private to the owner")
    void theFolderStaysClean(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId kept = ids.next();
        ArtifactId orphan = ids.next();
        ArtifactId removed = ids.next();
        store.append(kept, 0, new byte[] {1, 2, 3});
        store.append(orphan, 0, new byte[] {4});
        store.append(removed, 0, new byte[] {5});
        store.quarantine(orphan);
        store.delete(removed);

        Path root = dir.resolve("artifacts");
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(path -> !path.equals(root)).forEach(files::add);
        }
        assertThat(files).hasSize(3);
        boolean counted = Files.getFileStore(root).supportsFileAttributeView(UNIX_VIEW);
        for (Path path : files) {
            assertThat(Files.isSymbolicLink(path)).isFalse();
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                if (counted) {
                    assertThat(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).isEqualTo(1);
                }
                TestStorage.assertOwnerOnly(path);
            } else {
                assertThat(path.getFileName().toString()).isEqualTo("orphans");
            }
        }
        assertThat(store.stored()).containsExactly(kept);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0586")
    @Test
    @DisplayName("(file half): a second writer of the same file is refused as ARTIFACT_BUSY while another holder has it locked, and the file is not changed")
    void aLockedFileIsBusy(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        store.append(id, 0, new byte[] {1, 2});
        Path file = dir.resolve("artifacts").resolve(id.value());

        try (FileChannel holder = FileChannel.open(file, StandardOpenOption.WRITE); FileLock lock = holder.lock()) {
            assertThat(lock.isValid()).isTrue();
            assertRefused(() -> store.append(id, 2, new byte[] {3}), ArtifactErrorCode.ARTIFACT_BUSY);
            assertRefused(() -> store.truncate(id, 1), ArtifactErrorCode.ARTIFACT_BUSY);
        }

        assertThat(store.length(id)).isEqualTo(2);
        assertThat(store.append(id, 2, new byte[] {3}).storedBytes()).isEqualTo(3);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0587")
    @Test
    @DisplayName("sentinel write lock at Long.MAX_VALUE - 1 blocks concurrent writes as ARTIFACT_BUSY without blocking reads of data bytes on Windows")
    void sentinelWriteLockDoesNotBlockConcurrentReads(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();
        byte[] payload = fixtures.bytes(64, 0x55);
        store.append(id, 0, payload);
        Path file = dir.resolve("artifacts").resolve(id.value());

        try (FileChannel writer = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock sentinel = writer.tryLock(Long.MAX_VALUE - 1L, 1L, false)) {
            assertThat(sentinel).isNotNull();
            assertRefused(() -> store.append(id, 64, new byte[] {1}), ArtifactErrorCode.ARTIFACT_BUSY);
            assertThat(store.length(id)).isEqualTo(64L);
            assertThat(read(store, id)).isEqualTo(payload);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0588")
    @Test
    @DisplayName("quarantine retries boundedly on transient AccessDeniedException")
    void quarantineRetriesOnTransientAccessDenied(@TempDir Path dir) {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring keyring = new io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring(
            roots.keyring().resolve(io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring.DEFAULT_FILE_NAME),
            TestStorage.rules(), new SecureRandom(), java.time.Clock.systemUTC());
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(),
            new io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec(keyring, new SecureRandom()),
            (src, dst) -> {
                if (attempts.incrementAndGet() <= 2) {
                    throw new java.nio.file.AccessDeniedException(src.toString(), dst.toString(), "transient scanner lock");
                }
                Files.move(src, dst);
            }, _ -> { });
        ArtifactId id = ids.next();
        store.append(id, 0, new byte[] {7, 8, 9});

        store.quarantine(id);

        assertThat(attempts).hasValue(3);
        assertThat(store.stored()).isEmpty();
        assertThat(Files.exists(roots.artifacts().resolve("orphans").resolve(id.value()))).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0589")
    @Test
    @Tag("stress")
    @DisplayName("first chunks of the same artifact that arrive together give one winner, and every other one is told BUSY or CHUNK_CONFLICT, never a storage failure")
    void firstChunksThatArriveTogetherAreNeverAStorageFailure(@TempDir Path dir) throws Exception {
        FileArtifactPayloadStore store = storeIn(dir);
        int writers = 8;
        int rounds = 40;
        byte[] chunk = fixtures.bytes(1024, 0x39);
        try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
            try {
                for (int round = 0; round < rounds; round++) {
                    ArtifactId id = ids.next();
                    CountDownLatch start = new CountDownLatch(1);
                    List<Future<ErrorCode>> outcomes = new ArrayList<>();
                    for (int writer = 0; writer < writers; writer++) {
                        outcomes.add(pool.submit(() -> {
                            start.await();
                            try {
                                store.append(id, 0, chunk);
                                return null;
                            } catch (RequestRefusedException e) {
                                return e.code();
                            }
                        }));
                    }
                    start.countDown();
                    int won = 0;
                    for (Future<ErrorCode> outcome : outcomes) {
                        ErrorCode refusal = outcome.get(30, TimeUnit.SECONDS);
                        if (refusal == null) {
                            won++;
                        } else {
                            assertThat(refusal).as("the one who lost the race for the file is not told the disk failed").isIn(ArtifactErrorCode.ARTIFACT_BUSY,
                                ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
                        }
                    }
                    assertThat(won).as("exactly one first chunk is stored").isEqualTo(1);
                    assertThat(store.length(id)).isEqualTo(chunk.length);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0590")
    @Test
    @DisplayName("Refuses invalid offset/length, corrupted PAE1 payloads, transient AccessDeniedException retries, and ignores non-artifact files in orphans")
    void exercisesPayloadStoreErrorAndRetryBranches(@TempDir Path dir) throws IOException {
        FileArtifactPayloadStore store = storeIn(dir);
        ArtifactId id = ids.next();

        assertRefused(() -> store.append(id, -1, new byte[] {1}), ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        assertRefused(() -> store.append(id, 0, new byte[0]), ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        assertRefused(() -> store.truncate(id, -1), ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        assertRefused(() -> store.quarantine(id), ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        store.append(id, 0, new byte[] {1, 2, 3, 4});
        assertThat(store.rawFileSize(id)).isGreaterThan(4L);
        assertThat(store.usable().usableBytes()).isGreaterThan(0L);

        // Corrupt on-disk header -> length, open, append, truncate all report ARTIFACT_STORAGE_IO_ERROR
        Path file = dir.resolve("artifacts").resolve(id.value());
        Files.write(file, new byte[] {0, 1, 2});
        assertRefused(() -> store.length(id), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> {
            try (PayloadRead opened = store.open(id)) {
                throw new AssertionError("expected open() to fail" + ", got " + opened);
            }
        }, ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> store.append(id, 0, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> store.truncate(id, 0), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        // Non-matching file in orphans/ is ignored by held()
        Path orphans = dir.resolve("artifacts").resolve("orphans");
        Files.createDirectories(orphans);
        Files.writeString(orphans.resolve("README.txt"), "ignore-me", StandardCharsets.UTF_8);
        assertThat(store.held().files()).isZero();

        // Transient AccessDeniedException on quarantine retries and succeeds, then persistent AccessDeniedException fails with ARTIFACT_STORAGE_IO_ERROR
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts-retry"), dir.resolve("outputs-retry"));
        var keyring = new io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring(
            roots.keyring().resolve(io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring.DEFAULT_FILE_NAME),
            TestStorage.rules(), new SecureRandom(), java.time.Clock.systemUTC());
        var codec = new io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec(keyring, new SecureRandom());
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        FileArtifactPayloadStore retryingStore = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec, (src, dst) -> {
            if (attempts.incrementAndGet() <= 2) {
                throw new java.nio.file.AccessDeniedException(src.toString());
            }
            Files.move(src, dst);
        }, _ -> { });
        ArtifactId retryId = ids.next();
        retryingStore.append(retryId, 0, new byte[] {5, 6});
        retryingStore.quarantine(retryId);
        assertThat(attempts.get()).isEqualTo(3);

        FileArtifactPayloadStore alwaysDenied = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec, (src, _) -> {
            throw new java.nio.file.AccessDeniedException(src.toString());
        }, _ -> { });
        ArtifactId failId = ids.next();
        alwaysDenied.append(failId, 0, new byte[] {7, 8});
        assertRefused(() -> alwaysDenied.quarantine(failId), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0591")
    @Test
    @Tag("windows-only")
    @DisplayName("an unprivileged Windows NTFS junction (mklink /J) as artifacts root or payload entry is refused with ARTIFACT_STORAGE_UNSAFE")
    void ntfsJunctionRootAndEntryAreRefused(@TempDir Path dir) throws Exception {
        Path realRoot = Files.createDirectory(dir.resolve("real-root"));
        TestStorage.createNtfsJunction(dir.resolve("artifacts"), realRoot);

        FileArtifactPayloadStore junctionRootStore = storeIn(dir);
        assertRefused(junctionRootStore::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> junctionRootStore.append(ids.next(), 0, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);

        Path cleanDir = Files.createDirectory(dir.resolve("clean"));
        FileArtifactPayloadStore cleanStore = storeIn(cleanDir);
        cleanStore.stored();
        Path outside = Files.createDirectory(cleanDir.resolve("outside"));
        ArtifactId jId = ids.next();
        TestStorage.createNtfsJunction(cleanDir.resolve("artifacts").resolve(jId.value()), outside);

        assertRefused(cleanStore::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(() -> {
            try (PayloadRead opened = cleanStore.open(jId)) {
                throw new AssertionError("expected open() to fail" + ", got " + opened);
            }
        }, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0592")
    @Test
    @DisplayName("held() refuses a linked orphans directory (NTFS junction on Windows, symlink on POSIX) without reading external files")
    void heldRefusesLinkedOrphansDirectory(@TempDir Path dir) throws Exception {
        FileArtifactPayloadStore store = storeIn(dir);
        store.stored();
        Path externalOrphans = Files.createDirectories(dir.resolve("external-orphans"));
        ArtifactId externalId = ids.next();
        Files.writeString(externalOrphans.resolve(externalId.value()), "outside-orphan-payload", StandardCharsets.UTF_8);

        Path orphansLink = TestStorage.createDirectoryLink(dir.resolve("artifacts").resolve("orphans"), externalOrphans);
        try {
            assertRefused(store::held, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        } finally {
            Files.deleteIfExists(orphansLink);
        }
    }

    private FileArtifactPayloadStore storeIn(Path dir) {
        return new FileArtifactPayloadStore(new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs")), TestStorage.rules());
    }

    private byte[] read(FileArtifactPayloadStore store, ArtifactId id) throws IOException {
        try (PayloadRead read = store.open(id)) {
            return Channels.newInputStream(read.channel()).readAllBytes();
        }
    }

    /** Tries to make {@code link} a symbolic link to {@code target}; false (logged) where the file store or the user may not. */
    private boolean canLink(Path dir, Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            LOG.info("Symbolic links are not available in {}", dir, e);
            return false;
        }
    }

    private void assertRefused(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
}
