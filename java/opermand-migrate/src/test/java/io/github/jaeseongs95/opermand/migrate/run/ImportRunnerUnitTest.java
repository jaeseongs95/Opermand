package io.github.jaeseongs95.opermand.migrate.run;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.migrate.plan.LegacyTranslator;
import io.github.jaeseongs95.opermand.migrate.report.MigrationReport;
import io.github.jaeseongs95.opermand.migrate.source.LegacyDirectory;
import io.github.jaeseongs95.opermand.migrate.target.EmptyHistory;
import io.github.jaeseongs95.opermand.migrate.target.ExistingHistory;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ImportRunnerUnitTest {

    @Test
    @DisplayName("ImportRunner rolls back and cleans up newly created attachments on failure while preserving prior files")
    void rollbackCleansNewAttachmentsAndPreservesExisting(@TempDir Path tempDir) throws Exception {
        Path legacyDir = tempDir.resolve("legacy");
        Files.createDirectories(legacyDir);
        Path dataRoot = tempDir.resolve("data");
        StorageRoots roots = new StorageRoots(dataRoot.resolve("artifacts"), dataRoot.resolve("outputs"));
        Files.createDirectories(roots.attachments());
        Path preExisting = roots.attachments().resolve("existing.bin");
        Files.writeString(preExisting, "keep", StandardCharsets.UTF_8);

        MigrationReport report = new MigrationReport(MigrationReport.Mode.IMPORT);
        LegacyDirectory directory = new LegacyDirectory(legacyDir);
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
        // Intentional fingerprint mismatch so requireSourcesUnchanged() throws inside the transaction
        MigrationInput input = new MigrationInput(directory, List.of(), translator, List.of(), Map.of("operations.sqlite", "stale"), 10, report);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                try {
                    Files.writeString(roots.attachments().resolve("orphan-from-this-run.bin"), "tmp", StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                // Not reached on failure.
            }

            @Override
            public void rollback(TransactionStatus status) {
                // Simulated rollback.
            }
        };

        ImportRunner runner = new ImportRunner(input, () -> { }, new EmptyHistory(), null, txManager, roots);
        runner.run(new DefaultApplicationArguments());

        assertThat(report.errorMessage()).contains("rolled back").contains("changed while the migration read it");
        assertThat(Files.exists(preExisting)).isTrue();
        assertThat(Files.exists(roots.attachments().resolve("orphan-from-this-run.bin"))).isFalse();
    }

    @Test
    @DisplayName("ImportRunner handles missing attachments directory on failure and DryRunRunner captures store read failures")
    void missingAttachmentsDirectoryAndDryRunError(@TempDir Path tempDir) throws Exception {
        Path legacyDir = tempDir.resolve("legacy");
        Files.createDirectories(legacyDir);
        Path emptyRoot = tempDir.resolve("empty-data");
        StorageRoots roots = new StorageRoots(emptyRoot.resolve("artifacts"), emptyRoot.resolve("outputs"));

        MigrationReport importReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        LegacyDirectory directory = new LegacyDirectory(legacyDir);
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
        MigrationInput input = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, importReport);

        ImportRunner failingSchema = new ImportRunner(input, () -> {
            throw new IllegalStateException("schema unreadable");
        }, new EmptyHistory(), null, null, roots);
        failingSchema.run(new DefaultApplicationArguments());
        assertThat(importReport.errorMessage()).contains("schema unreadable");

        MigrationReport dryReport = new MigrationReport(MigrationReport.Mode.DRY_RUN);
        MigrationInput dryInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, dryReport);
        DryRunRunner dryRunner = new DryRunRunner(dryInput, new ExistingHistory() {
            @Override
            public Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key) {
                return Optional.empty();
            }

            @Override
            public Optional<OperationMetadataLookup.Entry> byId(OperationId id) {
                return Optional.empty();
            }

            @Override
            public int unknownOperations() {
                throw new IllegalStateException("store corrupt");
            }
        });
        dryRunner.run(new DefaultApplicationArguments());
        assertThat(dryReport.errorMessage()).contains("could not be read for the dry run").contains("store corrupt");

        // Regular file at attachments path prevents snapshot -> aborts before writing or deleting any data
        Path badAttachmentsRoot = tempDir.resolve("bad-att-root");
        StorageRoots badRoots = new StorageRoots(badAttachmentsRoot.resolve("artifacts"), badAttachmentsRoot.resolve("outputs"));
        Files.createDirectories(badRoots.attachments().getParent());
        Files.writeString(badRoots.attachments(), "not-a-directory", StandardCharsets.UTF_8);
        MigrationReport snapFailReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput snapInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, snapFailReport);
        new ImportRunner(snapInput, () -> { }, new EmptyHistory(), null, null, badRoots).run(new DefaultApplicationArguments());
        assertThat(snapFailReport.errorMessage()).contains("inspect existing attachments");
        assertThat(Files.readString(badRoots.attachments())).isEqualTo("not-a-directory");
    }

    @Test
    @DisplayName("ImportRunner skips linked directories during snapshot and rollback cleanup without traversing or deleting external files")
    void skipsLinkedDirectoriesDuringSnapshotAndRollbackCleanup(@TempDir Path tempDir) throws Exception {
        Path legacyDir = Files.createDirectories(tempDir.resolve("legacy"));
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside-secret-dir"));
        Path outsideExisting = Files.writeString(outsideDir.resolve("outside-existing.bin"), "keep-outside", StandardCharsets.UTF_8);

        Path dataRoot = tempDir.resolve("data");
        StorageRoots roots = new StorageRoots(dataRoot.resolve("artifacts"), dataRoot.resolve("outputs"));
        Files.createDirectories(roots.attachments().resolve("sub"));
        Path preExisting = Files.writeString(roots.attachments().resolve("existing.bin"), "keep", StandardCharsets.UTF_8);
        Path nestedExisting = Files.writeString(roots.attachments().resolve("sub").resolve("nested-existing.bin"), "keep-nested", StandardCharsets.UTF_8);
        Path linkedDir = createDirectoryLink(roots.attachments().resolve("linked"), outsideDir);

        try {
            MigrationReport report = new MigrationReport(MigrationReport.Mode.IMPORT);
            LegacyDirectory directory = new LegacyDirectory(legacyDir);
            LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
            MigrationInput input = new MigrationInput(directory, List.of(), translator, List.of(), Map.of("operations.sqlite", "stale"), 10, report);

            Path nestedOrphan = roots.attachments().resolve("sub").resolve("nested-orphan.bin");
            Path topOrphan = roots.attachments().resolve("orphan.bin");
            Path outsideNew = outsideDir.resolve("outside-new.bin");

            PlatformTransactionManager txManager = new PlatformTransactionManager() {
                @Override
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    try {
                        Files.writeString(topOrphan, "tmp", StandardCharsets.UTF_8);
                        Files.writeString(nestedOrphan, "tmp-nested", StandardCharsets.UTF_8);
                        Files.writeString(outsideNew, "must-not-be-deleted", StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return new SimpleTransactionStatus();
                }

                @Override
                public void commit(TransactionStatus status) {
                    // Not reached on failure.
                }

                @Override
                public void rollback(TransactionStatus status) {
                    // Simulated rollback.
                }
            };

            new ImportRunner(input, () -> { }, new EmptyHistory(), null, txManager, roots)
                .run(new DefaultApplicationArguments());

            assertThat(report.errorMessage()).contains("rolled back");
            assertThat(preExisting).exists();
            assertThat(nestedExisting).exists();
            assertThat(topOrphan).doesNotExist();
            assertThat(nestedOrphan).doesNotExist();
            assertThat(outsideExisting).exists();
            assertThat(outsideNew).exists();
            assertThat(Files.exists(linkedDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    @Test
    @DisplayName("ImportRunner tolerates unsafe attachments root during rollback cleanup and surfaces unreadable subdirectory failures during snapshot")
    void rollbackCleanupToleratesUnsafeRootAndSnapshotSurfacesUnreadableSubdir(@TempDir Path tempDir) throws Exception {
        Path legacyDir = Files.createDirectories(tempDir.resolve("legacy"));
        LegacyDirectory directory = new LegacyDirectory(legacyDir);
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());

        // 1. attachments absent at snapshot time, then replaced by a regular file before failure -> cleanup catches UnsafeStorageException and still reports rollback
        Path root1 = tempDir.resolve("data-cleanup-error");
        StorageRoots roots1 = new StorageRoots(root1.resolve("artifacts"), root1.resolve("outputs"));
        MigrationReport cleanupErrReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput cleanupErrInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, cleanupErrReport);
        ImportRunner cleanupErrRunner = new ImportRunner(cleanupErrInput, () -> {
            try {
                Files.createDirectories(roots1.attachments().getParent());
                Files.writeString(roots1.attachments(), "replaced-with-file", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw new IllegalStateException("schema failed mid-run");
        }, new EmptyHistory(), null, null, roots1);
        cleanupErrRunner.run(new DefaultApplicationArguments());
        assertThat(cleanupErrReport.errorMessage()).contains("rolled back").contains("schema failed mid-run");
        assertThat(Files.readString(roots1.attachments(), StandardCharsets.UTF_8)).isEqualTo("replaced-with-file");

        // 2. Unreadable subdirectory under attachments triggers visitFileFailed -> UncheckedIOException -> safe abort before writes
        Path root2 = tempDir.resolve("data-unreadable");
        StorageRoots roots2 = new StorageRoots(root2.resolve("artifacts"), root2.resolve("outputs"));
        Path unreadable = Files.createDirectories(roots2.attachments().resolve("unreadable"));
        MigrationReport unreadableReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput unreadableInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, unreadableReport);
        ImportRunner unreadableRunner = new ImportRunner(unreadableInput, () -> { }, new EmptyHistory(), null, null, roots2);

        FileStore store = Files.getFileStore(unreadable);
        if (store.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("---------"));
            try {
                if (isDirectoryReadDenied(unreadable)) {
                    unreadableRunner.run(new DefaultApplicationArguments());
                } else {
                    unreadableRunner.runWithWalker((_, visitor) ->
                        visitor.visitFileFailed(unreadable, new java.nio.file.AccessDeniedException(unreadable.toString())));
                }
                assertThat(unreadableReport.errorMessage()).contains("inspect existing attachments").contains("UncheckedIOException");
            } finally {
                Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("rwx------"));
            }
        } else {
            assertThat(store.supportsFileAttributeView("acl")).isTrue();
            AclFileAttributeView aclView = Files.getFileAttributeView(unreadable, AclFileAttributeView.class);
            List<AclEntry> original = aclView.getAcl();
            AclEntry denyRead = AclEntry.newBuilder()
                .setType(AclEntryType.DENY)
                .setPrincipal(aclView.getOwner())
                .setPermissions(AclEntryPermission.LIST_DIRECTORY, AclEntryPermission.READ_DATA)
                .build();
            aclView.setAcl(List.of(denyRead));
            try {
                if (isDirectoryReadDenied(unreadable)) {
                    unreadableRunner.run(new DefaultApplicationArguments());
                } else {
                    unreadableRunner.runWithWalker((_, visitor) ->
                        visitor.visitFileFailed(unreadable, new java.nio.file.AccessDeniedException(unreadable.toString())));
                }
                assertThat(unreadableReport.errorMessage()).contains("inspect existing attachments").contains("UncheckedIOException");
            } finally {
                aclView.setAcl(original);
            }
        }
    }

    @Test
    @DisplayName("ImportRunner deterministically aborts on snapshot visitFileFailed and continues deleting remaining orphans on cleanup visitFileFailed")
    void deterministicVisitFileFailedDuringSnapshotAndCleanup(@TempDir Path tempDir) throws Exception {
        Path legacyDir = Files.createDirectories(tempDir.resolve("legacy"));
        LegacyDirectory directory = new LegacyDirectory(legacyDir);
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());

        Path snapRoot = tempDir.resolve("data-snap");
        StorageRoots snapRoots = new StorageRoots(snapRoot.resolve("artifacts"), snapRoot.resolve("outputs"));
        Path unreadable = Files.createDirectories(snapRoots.attachments().resolve("unreadable"));
        MigrationReport snapReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput snapInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, snapReport);
        new ImportRunner(snapInput, () -> { }, new EmptyHistory(), null, null, snapRoots)
            .runWithWalker((_, visitor) -> visitor.visitFileFailed(unreadable, new java.nio.file.AccessDeniedException(unreadable.toString())));
        assertThat(snapReport.errorMessage()).contains("inspect existing attachments").contains("UncheckedIOException");

        // During rollback cleanup, one unreadable subdirectory must not prevent deleting remaining newly created attachments.
        Path cleanRoot = tempDir.resolve("data-clean");
        StorageRoots cleanRoots = new StorageRoots(cleanRoot.resolve("artifacts"), cleanRoot.resolve("outputs"));
        Files.createDirectories(cleanRoots.attachments());
        Path preExisting = Files.writeString(cleanRoots.attachments().resolve("keep.bin"), "keep", StandardCharsets.UTF_8);
        Path orphan = cleanRoots.attachments().resolve("orphan.bin");
        Path blockedSub = Files.createDirectories(cleanRoots.attachments().resolve("blocked"));
        MigrationReport cleanReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput cleanInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of("operations.sqlite", "stale"), 10, cleanReport);
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                try {
                    Files.writeString(orphan, "new-orphan", StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                // Not reached on failure.
            }

            @Override
            public void rollback(TransactionStatus status) {
                // Simulated rollback.
            }
        };
        java.util.concurrent.atomic.AtomicInteger walkCount = new java.util.concurrent.atomic.AtomicInteger();
        new ImportRunner(cleanInput, () -> { }, new EmptyHistory(), null, txManager, cleanRoots)
            .runWithWalker((root, visitor) -> {
                if (walkCount.incrementAndGet() == 1) {
                    Files.walkFileTree(root, visitor);
                    return;
                }
                visitor.visitFileFailed(blockedSub, new java.nio.file.AccessDeniedException(blockedSub.toString()));
                visitor.visitFile(orphan, Files.readAttributes(orphan, java.nio.file.attribute.BasicFileAttributes.class));
            });
        assertThat(cleanReport.errorMessage()).contains("rolled back");
        assertThat(preExisting).exists();
        assertThat(orphan).doesNotExist();
    }

    private static boolean isDirectoryReadDenied(Path dir) {
        try (var stream = Files.newDirectoryStream(dir)) {
            var iterator = stream.iterator();
            if (iterator.hasNext()) {
                iterator.next();
            }
            return false;
        } catch (IOException denied) {
            return true;
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(link, target);
    }
}
