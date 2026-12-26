package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;

import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.artifact.FileArtifactPayloadStore;
import io.github.jaeseongs95.opermand.store.output.OutputFiles;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * S2-DB-10: stores that write sensitive bytes (artifacts, command outputs) share one rule. They create folders and files private to their owner
 * and reuse existing entries regardless of broader permissions. They reject non-directories, non-regular files, and file stores with no privacy mechanism.
 * Tests run on whatever file store the machine provides (no skip), widening permissions via {@code TestStorage#openUp} (real NTFS ACLs on Windows).
 */
@VeridgerKind("SEC")
class PrivateStorageStoresTest {

    private static final ArtifactId ARTIFACT = new ArtifactId("a".repeat(48));
    private static final OutputId OUTPUT = new OutputId("c".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-SEC-0590")
    @Test
    @DisplayName("the artifact store makes its folder and its files private on this file store, and uses them")
    void theArtifactStoreCreatesPrivatePaths(@TempDir Path directory) throws IOException {
        Path root = directory.resolve("nested").resolve("artifacts");
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(new StorageRoots(root, directory.resolve("outputs")), TestStorage.rules());

        assertThat(store.append(ARTIFACT, 0, new byte[] {1, 2, 3}).storedBytes()).isEqualTo(3);

        TestStorage.assertOwnerOnly(root);
        TestStorage.assertOwnerOnly(root.getParent());
        TestStorage.assertOwnerOnly(root.resolve(ARTIFACT.value()));
        assertThat(store.length(ARTIFACT)).isEqualTo(3);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0591")
    @Test
    @DisplayName("the artifact store uses a root folder and a payload that others can use, changes no right, and answers every operation")
    void theArtifactStoreUsesWideRights(@TempDir Path directory) throws IOException {
        Path root = Files.createDirectory(directory.resolve("artifacts"));
        TestStorage.openUp(root);
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(new StorageRoots(root, directory.resolve("outputs")), TestStorage.rules());

        store.append(ARTIFACT, 0, new byte[] {1, 2, 3});
        Path file = root.resolve(ARTIFACT.value());
        TestStorage.openUp(file);

        assertThat(store.append(ARTIFACT, 3, new byte[] {4}).storedBytes()).isEqualTo(4);
        assertThat(store.length(ARTIFACT)).isEqualTo(4);
        assertThat(store.stored()).containsExactly(ARTIFACT);
        assertThat(store.usable().usableBytes()).isPositive();
        store.truncate(ARTIFACT, 2);
        assertThat(store.length(ARTIFACT)).isEqualTo(2);
        try (var read = store.open(ARTIFACT)) {
            assertThat(Channels.newInputStream(read.channel()).readAllBytes()).isEqualTo(new byte[] {1, 2});
        }
        assertThat(new String(Files.readAllBytes(file), 0, 4, StandardCharsets.UTF_8)).isEqualTo("PAE1");
        store.quarantine(ARTIFACT);
        assertThat(store.stored()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0592")
    @Test
    @DisplayName("the artifact store refuses a folder in place of a payload and a plain file in place of its root with ARTIFACT_STORAGE_UNSAFE, and keeps both as they are")
    void theArtifactStoreRefusesWhatIsNotAFileOrAFolder(@TempDir Path directory) throws IOException {
        Path root = Files.createDirectory(directory.resolve("artifacts"));
        Path folderInPlace = Files.createDirectory(root.resolve(ARTIFACT.value()));
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(new StorageRoots(root, directory.resolve("outputs")), TestStorage.rules());

        assertThatThrownBy(() -> store.length(ARTIFACT)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE));
        assertThatThrownBy(() -> store.append(ARTIFACT, 0, new byte[] {1})).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE));
        assertThat(folderInPlace).isDirectory();

        Path plain = Files.writeString(directory.resolve("plain-root"), "keep");
        FileArtifactPayloadStore onAFile = new FileArtifactPayloadStore(new StorageRoots(plain, directory.resolve("outputs")), TestStorage.rules());
        assertThatThrownBy(onAFile::stored).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE));
        assertThat(Files.readString(plain)).isEqualTo("keep");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0593")
    @Test
    @DisplayName(", S2-DB-10: a file store that no rule supports is refused by the artifact store with ARTIFACT_STORAGE_UNSAFE, not accepted as not checked, and nothing is created")
    void theArtifactStoreRefusesAFileStoreWithoutARule(@TempDir Path directory) {
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(new StorageRoots(directory.resolve("artifacts"), directory.resolve("outputs")), new PrivateStorages(List.of()));

        assertThatThrownBy(() -> store.append(ARTIFACT, 0, new byte[] {1})).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE));
        assertThat(Files.exists(directory.resolve("artifacts"), LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0594")
    @Test
    @DisplayName("the output folder and its files are created private; a folder and a file that others can use are used as they are")
    void theOutputFilesCreatePrivateAndUseWhatExists(@TempDir Path directory) throws IOException {
        Path created = directory.resolve("created");
        OutputFiles files = new OutputFiles(new StorageRoots(directory, created), TestStorage.rules());
        assertThat(files.directory()).isEqualTo(created.toAbsolutePath());
        TestStorage.assertOwnerOnly(created);
        Path madeByTheStore = files.path(OUTPUT, OutputFiles.PayloadKind.OUT);
        try (FileChannel channel = files.openFresh(madeByTheStore)) {
            assertThat(channel.size()).isZero();
        }
        TestStorage.assertOwnerOnly(madeByTheStore);

        Path open = Files.createDirectory(directory.resolve("open"));
        TestStorage.openUp(open);
        OutputFiles openFiles = new OutputFiles(new StorageRoots(directory, open), TestStorage.rules());
        Path inOpen = openFiles.path(OUTPUT, OutputFiles.PayloadKind.OUT);
        try (FileChannel channel = openFiles.openFresh(inOpen)) {
            assertThat(channel.size()).isZero();
        }
        TestStorage.openUp(inOpen);
        assertThat(openFiles.sizeOf(inOpen)).isZero();
        try (FileChannel channel = openFiles.openRead(inOpen)) {
            assertThat(channel.size()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0595")
    @Test
    @DisplayName("the output folder refuses a plain file in place of a folder and a folder in place of a payload (OUTPUT_CAPTURE_FAILED, the output has no code of its own), and so does a file store without a rule")
    void theOutputFilesRefuseWhatCannotBeUsed(@TempDir Path directory) throws IOException {
        Path plain = Files.writeString(directory.resolve("plain"), "keep");
        OutputFiles onAFile = new OutputFiles(new StorageRoots(directory, plain), TestStorage.rules());
        assertThatThrownBy(onAFile::directory).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED));
        assertThat(Files.readString(plain)).isEqualTo("keep");

        Path folder = Files.createDirectory(directory.resolve("outputs"));
        OutputFiles files = new OutputFiles(new StorageRoots(directory, folder), TestStorage.rules());
        Path folderInPlace = Files.createDirectory(files.path(OUTPUT, OutputFiles.PayloadKind.OUT));
        assertThatThrownBy(() -> files.sizeOf(folderInPlace)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED));
        assertThat(folderInPlace).isDirectory();

        OutputFiles withoutRule = new OutputFiles(new StorageRoots(directory, directory.resolve("other")), new PrivateStorages(List.of()));
        assertThatThrownBy(withoutRule::directory).isInstanceOf(RequestRefusedException.class);
        assertThat(Files.exists(directory.resolve("other"), LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0596")
    @Test
    @Tag("stress")
    @DisplayName("several first opens of the same new output file at the same moment all succeed; the file system decides who created each, and each file is owner only")
    void severalFirstOpensOfOneFileAllSucceed(@TempDir Path directory) throws Exception {
        OutputFiles files = new OutputFiles(new StorageRoots(directory, directory.resolve("outputs")), TestStorage.rules());
        int threads = 8;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            try {
                for (int round = 0; round < 15; round++) {
                    Path output = files.path(new OutputId(Integer.toHexString(round).repeat(48).substring(0, 48)), OutputFiles.PayloadKind.STREAM);
                    CyclicBarrier together = new CyclicBarrier(threads);
                    List<Future<Void>> results = new ArrayList<>();
                    for (int thread = 0; thread < threads; thread++) {
                        results.add(pool.submit(() -> {
                            together.await();
                            try (FileChannel channel = files.openAppend(output)) {
                                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(new byte[] {1});
                                while (buffer.hasRemaining()) {
                                    assertThat(channel.write(buffer)).isPositive();
                                }
                            }
                            return null;
                        }));
                    }
                    for (Future<Void> result : results) {
                        result.get();
                    }
                    assertThat(Files.size(output)).isEqualTo(threads);
                    TestStorage.assertOwnerOnly(output);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
