package io.github.jaeseongs95.opermand.store.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentLimits;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentMetadata;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException.Reason;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentIdGenerator;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;

/**
 * Edge-case and error-path tests for {@link Pat1Envelope}, {@link AttachmentKeyring}, {@link AttachmentFiles}, and {@link JdbcAttachmentStore}.
 */
class Pat1EnvelopeAndKeyringEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
    private static final AttachmentId ID = new AttachmentId("a".repeat(48));

    @Test
    @DisplayName("Pat1Envelope rejects truncated envelopes, bad magic, wrong version, malformed key length, and invalid cipher keys")
    void pat1EnvelopeRejectsMalformedEnvelopesAndBadKeys(@TempDir Path dir) {
        SecretKey validKey = new SecretKeySpec(new byte[32], "AES");
        SecretKey badKey = new SecretKeySpec(new byte[5], "AES");
        AttachmentKeyring ring = stubKeyring(dir, "k-1", validKey);
        Pat1Envelope env = new Pat1Envelope(ring, new SecureRandom());

        // Truncated envelope
        assertUnreadable(() -> env.decrypt(ID, AttachmentRole.COMMAND_TEXT, new byte[10]), Reason.CORRUPTED_ENVELOPE);

        // Valid baseline envelope for field tampering
        byte[] sealed = env.encrypt(ID, AttachmentRole.COMMAND_TEXT, "hello".getBytes(StandardCharsets.UTF_8));

        // Invalid magic
        byte[] badMagic = sealed.clone();
        badMagic[0] = 'X';
        assertUnreadable(() -> env.decrypt(ID, AttachmentRole.COMMAND_TEXT, badMagic), Reason.CORRUPTED_ENVELOPE);

        // Unsupported version
        byte[] badVersion = sealed.clone();
        badVersion[4] = 2;
        assertUnreadable(() -> env.decrypt(ID, AttachmentRole.COMMAND_TEXT, badVersion), Reason.CORRUPTED_ENVELOPE);

        // Zero keyId length
        byte[] zeroKeyLen = sealed.clone();
        zeroKeyLen[5] = 0;
        assertUnreadable(() -> env.decrypt(ID, AttachmentRole.COMMAND_TEXT, zeroKeyLen), Reason.CORRUPTED_ENVELOPE);

        // KeyId length pushes past available ciphertext + tag
        byte[] oversizedKeyLen = sealed.clone();
        oversizedKeyLen[5] = (byte) 200;
        assertUnreadable(() -> env.decrypt(ID, AttachmentRole.COMMAND_TEXT, oversizedKeyLen), Reason.CORRUPTED_ENVELOPE);

        // Invalid keyId length on encrypt (0 and >255)
        Pat1Envelope emptyIdEnv = new Pat1Envelope(stubKeyring(dir, "", validKey), new SecureRandom());
        assertThatThrownBy(() -> emptyIdEnv.encrypt(ID, AttachmentRole.COMMAND_TEXT, new byte[] {1}))
                .isInstanceOf(IllegalStateException.class);
        Pat1Envelope longIdEnv = new Pat1Envelope(stubKeyring(dir, "k".repeat(256), validKey), new SecureRandom());
        assertThatThrownBy(() -> longIdEnv.encrypt(ID, AttachmentRole.COMMAND_TEXT, new byte[] {1}))
                .isInstanceOf(IllegalStateException.class);

        // Invalid AES key size triggers GeneralSecurityException during encrypt and decrypt
        Pat1Envelope badKeyEnv = new Pat1Envelope(stubKeyring(dir, "k-1", badKey), new SecureRandom());
        assertThatThrownBy(() -> badKeyEnv.encrypt(ID, AttachmentRole.COMMAND_TEXT, new byte[] {1}))
                .isInstanceOf(IllegalStateException.class);
        assertUnreadable(() -> badKeyEnv.decrypt(ID, AttachmentRole.COMMAND_TEXT, sealed), Reason.CORRUPTED_ENVELOPE);
    }

    @Test
    @DisplayName("AttachmentKeyring resolves default or override path and wraps read/persist I/O errors cleanly")
    void attachmentKeyringPathResolutionAndIoErrors(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));

        AttachmentKeyring defaultRing = new AttachmentKeyring(roots, TestStorage.rules(), new SecureRandom(), CLOCK, null);
        assertThat(defaultRing.keyFile()).isEqualTo(roots.keyring().resolve(AttachmentKeyring.DEFAULT_FILE_NAME).toAbsolutePath());

        Path overridePath = dir.resolve("custom.keys");
        ObjectProvider<AttachmentKeyLocation> provider = new FixedProvider<>(new AttachmentKeyLocation(overridePath));
        AttachmentKeyring overrideRing = new AttachmentKeyring(roots, TestStorage.rules(), new SecureRandom(), CLOCK, provider);
        assertThat(overrideRing.keyFile()).isEqualTo(overridePath.toAbsolutePath());

        // Persisting onto a non-empty directory causes Files.move to fail with IOException and cleans up temp file
        Path dirAsKeyFile = Files.createDirectories(dir.resolve("dir-as-keyfile"));
        Files.writeString(dirAsKeyFile.resolve("child.txt"), "keep", StandardCharsets.UTF_8);
        Path persistTarget = dir.resolve("persist-fail");
        Files.createDirectories(persistTarget);
        Files.writeString(persistTarget.resolve("blocker"), "x", StandardCharsets.UTF_8);
        AttachmentKeyring persistFailRing = new AttachmentKeyring(persistTarget, TestStorage.rules(), new SecureRandom(), CLOCK);
        // Existing path is a directory, so ensureLoaded sees Files.exists -> reloadFromDisk -> UnsafeStorageException
        // To hit persist() IOException, pass a non-existent path whose parent is a regular file
        Path regularFileAsParent = Files.writeString(dir.resolve("file-parent"), "not-a-dir", StandardCharsets.UTF_8);
        AttachmentKeyring badParentRing = new AttachmentKeyring(regularFileAsParent.resolve("k.keys"), TestStorage.rules(), new SecureRandom(), CLOCK);
        assertThatThrownBy(badParentRing::activeKey).isInstanceOf(RuntimeException.class);

        // Persist move failure rolls back without leaving temporary files behind; non-regular target on reload fails safely
        Path moveFailTarget = dir.resolve("move-fail.keys");
        AttachmentKeyring moveFailRing = new AttachmentKeyring(moveFailTarget, TestStorage.rules(), new SecureRandom(), CLOCK);
        moveFailRing.activeKey();
        Files.delete(moveFailTarget);
        Files.createDirectories(moveFailTarget);
        Files.writeString(moveFailTarget.resolve("nested"), "block-replace", StandardCharsets.UTF_8);
        assertThatThrownBy(moveFailRing::rotate).isInstanceOf(RuntimeException.class);
        io.github.jaeseongs95.opermand.store.storage.PrivateFileVault failingVault =
            new io.github.jaeseongs95.opermand.store.storage.PrivateFileVault(
                TestStorage.rules(),
                (src, dst, opts) -> {
                    throw new IOException("simulated move failure");
                },
                p -> { },
                ms -> { });
        AttachmentKeyring persistFailVaultRing = new AttachmentKeyring(dir.resolve("persist-vault.keys"),
            TestStorage.rules(), failingVault, new SecureRandom(), CLOCK);
        assertThatThrownBy(persistFailVaultRing::activeKey).isInstanceOf(UncheckedIOException.class);
        // Verify temp file was cleaned up
        try (var list = Files.list(dir)) {
            assertThat(list.map(p -> p.getFileName().toString()).noneMatch(n -> n.startsWith(".tmp-keyring-"))).isTrue();
        }
        // Concurrent rotate across two AttachmentKeyring instances preserves both keys without losing either
        Path sharedKeys = dir.resolve("shared.keys");
        AttachmentKeyring ringA = new AttachmentKeyring(sharedKeys, TestStorage.rules(), new SecureRandom(), CLOCK);
        AttachmentKeyring ringB = new AttachmentKeyring(sharedKeys, TestStorage.rules(), new SecureRandom(), CLOCK);
        String k0 = ringA.activeKey().keyId();
        String k1 = ringA.rotate().keyId();
        String k2 = ringB.rotate().keyId();
        AttachmentKeyring verifier = new AttachmentKeyring(sharedKeys, TestStorage.rules(), new SecureRandom(), CLOCK);
        assertThat(verifier.findKey(k0)).isPresent();
        assertThat(verifier.findKey(k1)).isPresent();
        assertThat(verifier.findKey(k2)).isPresent();

        // Wide permissions on existing attachment.keys are refused fail-closed on load
        Path wideKeys = dir.resolve("wide.keys");
        AttachmentKeyring wideWriter = new AttachmentKeyring(wideKeys, TestStorage.rules(), new SecureRandom(), CLOCK);
        wideWriter.activeKey();
        TestStorage.openUp(wideKeys);
        AttachmentKeyring wideReader = new AttachmentKeyring(wideKeys, TestStorage.rules(), new SecureRandom(), CLOCK);
        assertThatThrownBy(wideReader::activeKey).isInstanceOf(UnsafeStorageException.class);

        // Rotating after the on-disk keyfile was removed skips disk reload and re-persists all keys
        Path deletedBeforeRotate = dir.resolve("deleted-before-rotate.keys");
        AttachmentKeyring deletedRing = new AttachmentKeyring(deletedBeforeRotate, TestStorage.rules(), new SecureRandom(), CLOCK);
        AttachmentKeyring.KeyEntry beforeDelete = deletedRing.activeKey();
        Files.delete(deletedBeforeRotate);
        AttachmentKeyring.KeyEntry afterRotate = deletedRing.rotate();
        assertThat(afterRotate.keyId()).isNotEqualTo(beforeDelete.keyId());
        assertThat(deletedRing.findKey(beforeDelete.keyId())).isPresent();
        assertThat(deletedRing.findKey(afterRotate.keyId())).isPresent();

        // Invalid FileLock during initialization and rotate throws IOException wrapped in UncheckedIOException
        Path invalidInitKeys = dir.resolve("invalid-init-lock.keys");
        Path invalidLockKeys = dir.resolve("invalid-lock.keys");
        PrivateStorages realStorages = TestStorage.rules();
        FileChannel invalidLockChannel = Mockito.mock(FileChannel.class);
        FileLock invalidLock = Mockito.mock(FileLock.class);
        Mockito.when(invalidLock.isValid()).thenReturn(false);
        Mockito.when(invalidLockChannel.lock()).thenReturn(invalidLock);
        PrivateStorage interceptLockRule = new PrivateStorage() {
            @Override
            public boolean supports(FileStore store) {
                return true;
            }

            @Override
            public void createFolder(Path folder) throws IOException {
                realStorages.createFolder(folder);
            }

            @Override
            public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
                if (file.getFileName() != null && file.getFileName().toString().endsWith(".lock")) {
                    return invalidLockChannel;
                }
                return realStorages.open(file, options);
            }

            @Override
            public void verifyOwnerOnly(Path file) throws IOException {
                realStorages.requireOwnerOnlyFile(file);
            }
        };
        AttachmentKeyring invalidInitRing = new AttachmentKeyring(
            invalidInitKeys, new PrivateStorages(List.of(interceptLockRule)), new SecureRandom(), CLOCK);
        assertThatThrownBy(invalidInitRing::activeKey)
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class)
            .hasMessageContaining("Failed to initialize");

        // Pre-initialize with realStorages, then verify rotate fails on invalid FileLock
        new AttachmentKeyring(invalidLockKeys, realStorages, new SecureRandom(), CLOCK).activeKey();
        AttachmentKeyring invalidLockRing = new AttachmentKeyring(
            invalidLockKeys, new PrivateStorages(List.of(interceptLockRule)), new SecureRandom(), CLOCK);
        invalidLockRing.activeKey();
        assertThatThrownBy(invalidLockRing::rotate)
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class)
            .hasMessageContaining("Failed to rotate");

        // Filesystem root (no parent directory) is rejected as a non-regular keyring file
        AttachmentKeyring rootRing = new AttachmentKeyring(dir.getRoot(), TestStorage.rules(), new SecureRandom(), CLOCK);
        assertThatThrownBy(rootRing::activeKey).isInstanceOf(UnsafeStorageException.class);
    }

    @Test
    @DisplayName("AttachmentFiles handles write/read/delete/quarantine I/O failures and filters non-matching bucket entries")
    void attachmentFilesHandlesErrorsAndDirectoryScanningEdgeCases(@TempDir Path dir) throws Exception {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        AttachmentFiles files = new AttachmentFiles(roots, TestStorage.rules(), new SecureRandom());

        // Quarantine on missing file is a no-op
        files.quarantine(ID);
        assertThat(Files.exists(files.quarantinePathOf(ID))).isFalse();

        // Write valid attachment, then scan with mixed valid and invalid entries
        files.write(ID, new byte[] {1, 2, 3});
        Path validFile = files.pathOf(ID);
        Files.setLastModifiedTime(validFile, FileTime.from(T0.minusSeconds(60)));

        // Non-matching bucket names, regular file with bucket name, non-matching entry name, subdirectory with 48-hex name
        Files.createDirectories(roots.attachments().resolve("zz"));
        Files.writeString(roots.attachments().resolve("ab"), "regular-file-not-dir", StandardCharsets.UTF_8);
        Files.writeString(roots.attachments().resolve("aa").resolve("not-an-id"), "ignore", StandardCharsets.UTF_8);
        Files.createDirectories(roots.attachments().resolve("aa").resolve("b".repeat(48)));
        // Newer file than cutoff should be excluded
        AttachmentId newerId = new AttachmentId("aa" + "c".repeat(46));
        files.write(newerId, new byte[] {9});
        Files.setLastModifiedTime(files.pathOf(newerId), FileTime.from(T0.plusSeconds(60)));

        assertThat(files.storedFilesOlderThan(T0)).containsExactly(ID);

        // Reading a directory at attachment path triggers IO_ERROR
        AttachmentId dirId = new AttachmentId("aa" + "b".repeat(46));
        Path dirAtId = files.pathOf(dirId);
        Files.createDirectories(dirAtId);
        Files.writeString(dirAtId.resolve("nested"), "x", StandardCharsets.UTF_8);
        assertUnreadable(() -> files.read(dirId, AttachmentRole.COMMAND_TEXT), Reason.IO_ERROR);

        // Deleting a non-empty directory triggers UncheckedIOException
        assertThatThrownBy(() -> files.deleteIfExists(dirId)).isInstanceOf(UncheckedIOException.class);

        // Writing onto a non-empty directory triggers UncheckedIOException
        assertThatThrownBy(() -> files.write(dirId, new byte[] {1})).isInstanceOf(UncheckedIOException.class);

        // Quarantining when quarantine path is a regular file triggers UncheckedIOException
        Path quarantineBlocker = roots.attachments().resolve("quarantine");
        Files.writeString(quarantineBlocker, "blocker", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> files.quarantine(ID)).isInstanceOf(RuntimeException.class);
        Files.delete(quarantineBlocker);

        // Symlink / NTFS junction at keyring or attachment bucket is refused without following on both POSIX and Windows
        Path realTarget = Files.createDirectories(dir.resolve("link-target"));
        AttachmentId linkedChildId = new AttachmentId("ac" + "d".repeat(46));
        Path linkedChildFile = realTarget.resolve(linkedChildId.value());
        Files.write(linkedChildFile, new byte[] {9, 9});
        Files.setLastModifiedTime(linkedChildFile, FileTime.from(T0.minusSeconds(60)));
        Path linkedScanBucket = TestStorage.createDirectoryLink(roots.attachments().resolve("ac"), realTarget);
        assertThat(files.storedFilesOlderThan(T0)).doesNotContain(linkedChildId);
        Files.deleteIfExists(linkedScanBucket);

        Files.write(realTarget.resolve(ID.value()), new byte[] {9, 9});
        Path linkedBucket = roots.attachments().resolve(ID.bucket());
        TestStorage.deleteTree(linkedBucket);
        TestStorage.createDirectoryLink(linkedBucket, realTarget);
        assertUnreadable(() -> files.read(ID, AttachmentRole.COMMAND_TEXT), Reason.IO_ERROR);
        Path linkedKeyParent = TestStorage.createDirectoryLink(dir.resolve("linked-keys"), realTarget);
        Files.writeString(realTarget.resolve("attachment.keys"), "# bad\n", StandardCharsets.UTF_8);
        AttachmentKeyring linkedRing = new AttachmentKeyring(linkedKeyParent.resolve("attachment.keys"), TestStorage.rules(), new SecureRandom(), CLOCK);
        assertThatThrownBy(linkedRing::activeKey).isInstanceOf(UnsafeStorageException.class);
        Files.deleteIfExists(linkedBucket);
        Files.deleteIfExists(linkedKeyParent);
    }

    @Test
    @DisplayName("JdbcAttachmentStore detects decrypted size mismatch and short-circuits empty candidate id queries")
    void jdbcAttachmentStoreDetectsSizeMismatchAndEmptyCandidateSet(@TempDir Path dir) {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        AttachmentKeyring keyring = new AttachmentKeyring(roots.keyring().resolve("attachment.keys"), TestStorage.rules(), new SecureRandom(), CLOCK);
        AttachmentFiles files = new AttachmentFiles(roots, TestStorage.rules(), new SecureRandom());
        Pat1Envelope env = new Pat1Envelope(keyring, new SecureRandom());
        AttachmentRowRepository repo = Mockito.mock(AttachmentRowRepository.class);
        JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        AttachmentIdGenerator ids = new AttachmentIdGenerator(new java.util.Random(1L));

        JdbcAttachmentStore store = new JdbcAttachmentStore(repo, aggregates, files, env, ids, new Sha256Digester(), CLOCK, AttachmentLimits.defaults());
        assertThat(store.existingMetadataIds(List.of())).isEmpty();

        byte[] payload = "actual-bytes".getBytes(StandardCharsets.UTF_8);
        var prepared = store.prepare(AttachmentRole.COMMAND_TEXT, payload);
        AttachmentMetadata wrongSizeMeta = new AttachmentMetadata(prepared.metadata().id(), AttachmentRole.COMMAND_TEXT, payload.length + 5,
                prepared.metadata().sha256(), T0);

        assertUnreadable(() -> store.decrypt(wrongSizeMeta, AttachmentRole.COMMAND_TEXT), Reason.SIZE_MISMATCH);
    }

    @Test
    @DisplayName("AttachmentKeyring serializes concurrent initial creation and preserves prior in-memory keys when disk reload fails")
    void attachmentKeyringConcurrentInitAndAtomicReload(@TempDir Path dir) throws Exception {
        // 1. Concurrent first-time initialization across 6 independent keyring instances must never crash or overwrite keys
        Path sharedKeyFile = dir.resolve("concurrent-init").resolve("attachment.keys");
        int threads = 6;
        CyclicBarrier startGate = new CyclicBarrier(threads);
        List<Future<String>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    AttachmentKeyring ring = new AttachmentKeyring(sharedKeyFile, TestStorage.rules(), new SecureRandom(), CLOCK);
                    startGate.await(5, TimeUnit.SECONDS);
                    return ring.activeKey().keyId();
                }));
            }
            Set<String> observedIds = new HashSet<>();
            for (Future<String> future : futures) {
                observedIds.add(future.get(10, TimeUnit.SECONDS));
            }
            assertThat(observedIds).hasSize(1);
        }

        // 2. Corrupt disk reload (duplicate key id) throws IllegalStateException without destroying loaded activeKey()
        Path atomicKeyFile = dir.resolve("atomic-reload").resolve("attachment.keys");
        AttachmentKeyring ring = new AttachmentKeyring(atomicKeyFile, TestStorage.rules(), new SecureRandom(), CLOCK);
        AttachmentKeyring.KeyEntry originalActive = ring.activeKey();
        String validB64 = Base64.getEncoder().encodeToString(new byte[32]);
        String corruptedContent = "# PAT1-KEYRING v1\n"
            + "k-dup RETIRED " + T0 + " " + validB64 + "\n"
            + "k-dup RETIRED " + T0 + " " + validB64 + "\n"
            + originalActive.keyId() + " ACTIVE " + T0 + " " + validB64 + "\n";
        Files.writeString(atomicKeyFile, corruptedContent, StandardCharsets.UTF_8);

        assertThatThrownBy(() -> ring.findKey("k-trigger-reload"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Duplicate key id");
        AttachmentKeyring.KeyEntry afterFailedReload = ring.activeKey();
        assertThat(afterFailedReload.keyId()).isEqualTo(originalActive.keyId());
        assertThat(afterFailedReload.secretKey().getEncoded()).isEqualTo(originalActive.secretKey().getEncoded());

        // 3. Constructor proactively rejects UNC and reserved device paths before any OS I/O
        assertThatThrownBy(() -> new AttachmentKeyring(Path.of("\\\\127.0.0.1\\share\\attachment.keys"),
            TestStorage.rules(), new SecureRandom(), CLOCK))
            .isInstanceOf(UnsafeStorageException.class);
        assertThatThrownBy(() -> new AttachmentKeyring(dir.resolve("CON"),
            TestStorage.rules(), new SecureRandom(), CLOCK))
            .isInstanceOf(UnsafeStorageException.class);

        // 4. First-time creation recovers deterministically when another process creates the file before CREATE_NEW move completes
        Path raceKeyFile = dir.resolve("create-race").resolve("attachment.keys");
        AttachmentKeyring externalWinner = new AttachmentKeyring(raceKeyFile, TestStorage.rules(), new SecureRandom(), CLOCK);
        java.util.concurrent.atomic.AtomicReference<String> winnerId = new java.util.concurrent.atomic.AtomicReference<>();
        io.github.jaeseongs95.opermand.store.storage.PrivateFileVault racingVault =
            new io.github.jaeseongs95.opermand.store.storage.PrivateFileVault(
                TestStorage.rules(),
                (src, dst, opts) -> {
                    // Simulate another process creating the keyring right before our CREATE_NEW move executes
                    String keyId = "k-external-winner";
                    String b64 = Base64.getEncoder().encodeToString(new byte[32]);
                    String content = "# PAT1-KEYRING v1\n" + keyId + " ACTIVE " + T0 + " " + b64 + "\n";
                    new io.github.jaeseongs95.opermand.store.storage.PrivateFileVault(TestStorage.rules())
                        .createNewOwnerOnly(dst, content.getBytes(StandardCharsets.UTF_8));
                    winnerId.set(keyId);
                    Files.move(src, dst, opts);
                },
                p -> { },
                ms -> { });
        AttachmentKeyring loserRing = new AttachmentKeyring(raceKeyFile, TestStorage.rules(), racingVault, new SecureRandom(), CLOCK);
        AttachmentKeyring.KeyEntry loadedAfterRace = loserRing.activeKey();
        assertThat(loadedAfterRace.keyId()).isEqualTo(winnerId.get());
        assertThat(externalWinner.activeKey().keyId()).isEqualTo(winnerId.get());

        // 5. IOException during parent directory link inspection in validateKeyFileChain is wrapped in UncheckedIOException
        io.github.jaeseongs95.opermand.store.storage.PrivateFileVault inspectFailVault =
            Mockito.mock(io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.class);
        Mockito.doThrow(new IOException("simulated parent inspect failure"))
            .when(inspectFailVault).requireDirectoryNonLink(Mockito.any());
        AttachmentKeyring inspectFailRing = new AttachmentKeyring(
            dir.resolve("inspect-fail").resolve("attachment.keys"),
            TestStorage.rules(), inspectFailVault, new SecureRandom(), CLOCK);
        assertThatThrownBy(inspectFailRing::activeKey)
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("Failed to inspect attachment keyring path")
            .hasCauseInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("AttachmentFiles.read rejects linked buckets before checking file existence so missing and present files yield IO_ERROR uniformly")
    void attachmentFilesReadRejectsLinkedBucketBeforeExistenceCheck(@TempDir Path dir) throws Exception {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        AttachmentFiles files = new AttachmentFiles(roots, TestStorage.rules(), new SecureRandom());
        Path externalDir = Files.createDirectories(dir.resolve("external-bucket"));
        AttachmentId presentId = new AttachmentId("ab" + "1".repeat(46));
        AttachmentId absentId = new AttachmentId("ab" + "2".repeat(46));
        Files.writeString(externalDir.resolve(presentId.value()), "outside-data", StandardCharsets.UTF_8);

        Files.createDirectories(roots.attachments());
        Path linkedBucket = TestStorage.createDirectoryLink(roots.attachments().resolve("ab"), externalDir);
        try {
            assertUnreadable(() -> files.read(presentId, AttachmentRole.COMMAND_TEXT), Reason.IO_ERROR);
            assertUnreadable(() -> files.read(absentId, AttachmentRole.COMMAND_TEXT), Reason.IO_ERROR);
        } finally {
            Files.deleteIfExists(linkedBucket);
        }
    }

    private AttachmentKeyring stubKeyring(Path dir, String keyId, SecretKey key) {
        return new AttachmentKeyring(dir.resolve("stub.keys"), TestStorage.rules(), new SecureRandom(), CLOCK) {
            @Override
            public synchronized KeyEntry activeKey() {
                return new KeyEntry(keyId, key);
            }

            @Override
            public synchronized Optional<SecretKey> findKey(String id) {
                return keyId.equals(id) ? Optional.of(key) : Optional.empty();
            }
        };
    }

    private void assertUnreadable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, Reason expected) {
        assertThatThrownBy(call).isInstanceOfSatisfying(AttachmentUnreadableException.class, e -> assertThat(e.reason()).isEqualTo(expected));
    }

    private record FixedProvider<T>(T value) implements ObjectProvider<T> {
        @Override public T getObject(Object... args) { return value; }
        @Override public T getIfAvailable() { return value; }
        @Override public T getIfUnique() { return value; }
        @Override public T getObject() { return value; }
    }
}
