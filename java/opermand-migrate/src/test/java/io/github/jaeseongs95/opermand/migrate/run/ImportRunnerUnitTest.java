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
import java.nio.file.DirectoryIteratorException;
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
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
class ImportRunnerUnitTest {

    private static final Logger LOG = LoggerFactory.getLogger(ImportRunnerUnitTest.class);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3580")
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
        ImportRunner runner = createRollbackImportRunner(legacyDir, roots, report);
        runner.run(new DefaultApplicationArguments());

        assertThat(report.errorMessage()).contains("rolled back").contains("changed while the migration read it");
        assertThat(Files.exists(preExisting)).isTrue();
        assertThat(Files.exists(roots.attachments().resolve("orphan-from-this-run.bin"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3581")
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
        DryRunRunner dryRunner = createCorruptHistoryDryRunner(directory, translator, dryReport);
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3582")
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

            PlatformTransactionManager txManager = writingTxManager(() -> {
                try {
                    Files.writeString(topOrphan, "tmp", StandardCharsets.UTF_8);
                    Files.writeString(nestedOrphan, "tmp-nested", StandardCharsets.UTF_8);
                    Files.writeString(outsideNew, "must-not-be-deleted", StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3583")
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
                verifyUnreadableOrLogBypass(unreadableRunner, unreadable, unreadableReport);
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
                verifyUnreadableOrLogBypass(unreadableRunner, unreadable, unreadableReport);
            } finally {
                aclView.setAcl(original);
            }
        }
    }

    private static void verifyUnreadableOrLogBypass(ImportRunner runner, Path unreadable, MigrationReport report) throws IOException {
        if (isDirectoryReadDenied(unreadable)) {
            runner.run(new DefaultApplicationArguments());
            assertThat(report.errorMessage()).contains("inspect existing attachments").contains("UncheckedIOException");
        } else {
            // Elevated account bypasses OS directory read denial; deterministic visitFileFailed coverage runs separately.
            FileStore store = Files.getFileStore(unreadable);
            if (store.supportsFileAttributeView("posix")) {
                assertThat(Files.getPosixFilePermissions(unreadable)).isEmpty();
            } else {
                AclFileAttributeView aclView = Files.getFileAttributeView(unreadable, AclFileAttributeView.class);
                assertThat(aclView.getAcl()).anyMatch(entry -> entry.type() == AclEntryType.DENY);
            }
            LOG.warn("OS directory read denial bypassed by current principal on {}; deterministic test covers visitFileFailed", unreadable);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3584")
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
        PlatformTransactionManager txManager = writingTxManager(() -> {
            try {
                Files.writeString(orphan, "new-orphan", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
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

        // Error escaping transaction cleans up newly created orphan files and rethrows Error
        Path errRoot = tempDir.resolve("data-err-tx");
        StorageRoots errRoots = new StorageRoots(errRoot.resolve("artifacts"), errRoot.resolve("outputs"));
        Files.createDirectories(errRoots.attachments());
        Path errOrphan = errRoots.attachments().resolve("err-orphan.bin");
        MigrationReport errReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput errInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, errReport);
        PlatformTransactionManager throwingErrorTx = writingTxManager(() -> {
            try {
                Files.writeString(errOrphan, "orphan", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw new AssertionError("simulated fatal migration error");
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            new ImportRunner(errInput, () -> { }, new EmptyHistory(), null, throwingErrorTx, errRoots)
                .run(new DefaultApplicationArguments())
        ).isInstanceOf(AssertionError.class).hasMessageContaining("simulated fatal migration error");
        assertThat(errOrphan).doesNotExist();

        // First orphan deletion IOException must not stop deleting remaining orphans, and cleanup failures stay suppressed on primary Error.
        Path multiRoot = tempDir.resolve("data-multi-orphan");
        StorageRoots multiRoots = new StorageRoots(multiRoot.resolve("artifacts"), multiRoot.resolve("outputs"));
        Files.createDirectories(multiRoots.attachments());
        Path orphan1 = multiRoots.attachments().resolve("01-orphan.bin");
        Path orphan2 = multiRoots.attachments().resolve("02-orphan.bin");
        MigrationReport multiReport = new MigrationReport(MigrationReport.Mode.IMPORT);
        MigrationInput multiInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, multiReport);
        PlatformTransactionManager multiErrTx = writingTxManager(() -> {
            try {
                Files.writeString(orphan1, "one", StandardCharsets.UTF_8);
                Files.writeString(orphan2, "two", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw new AssertionError("primary multi failure");
        });
        java.util.concurrent.atomic.AtomicInteger walkIdx = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            new ImportRunner(multiInput, () -> { }, new EmptyHistory(), null, multiErrTx, multiRoots)
                .runWithWalker((root, visitor) -> {
                    if (walkIdx.incrementAndGet() == 1) {
                        Files.walkFileTree(root, visitor);
                        return;
                    }
                    visitor.visitFileFailed(orphan1, new java.nio.file.AccessDeniedException(orphan1.toString()));
                    visitor.visitFile(orphan2, Files.readAttributes(orphan2, java.nio.file.attribute.BasicFileAttributes.class));
                })
        ).isInstanceOfSatisfying(AssertionError.class, err -> {
            assertThat(err).hasMessageContaining("primary multi failure");
            assertThat(err.getSuppressed()).anyMatch(s -> s instanceof java.nio.file.AccessDeniedException);
        });
        assertThat(orphan2).doesNotExist();
        // Real visitFile delete failure via read-only/unremovable directory substituted at orphan1 (Files.deleteIfExists throws DirectoryNotEmptyException)
        Path dirFailRoot = tempDir.resolve("data-dir-delete-fail");
        StorageRoots dirFailRoots = new StorageRoots(dirFailRoot.resolve("artifacts"), dirFailRoot.resolve("outputs"));
        Files.createDirectories(dirFailRoots.attachments());
        Path fakeFile = Files.createDirectories(dirFailRoots.attachments().resolve("01-nonempty-dir"));
        Files.writeString(fakeFile.resolve("child.txt"), "x", StandardCharsets.UTF_8);
        Path realOrphan = dirFailRoots.attachments().resolve("02-real-orphan.bin");
        MigrationInput dirFailInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, new MigrationReport(MigrationReport.Mode.IMPORT));
        PlatformTransactionManager dirFailTx = writingTxManager(() -> {
            try {
                Files.writeString(realOrphan, "delete-me", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw new AssertionError("primary visitFile delete failure");
        });
        java.nio.file.attribute.BasicFileAttributes regularAttrs = Files.readAttributes(realOrphan.getParent().getParent(), java.nio.file.attribute.BasicFileAttributes.class);
        java.util.concurrent.atomic.AtomicInteger walkIdx2 = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            new ImportRunner(dirFailInput, () -> { }, new EmptyHistory(), null, dirFailTx, dirFailRoots)
                .runWithWalker((root, visitor) -> {
                    if (walkIdx2.incrementAndGet() == 1) {
                        Files.walkFileTree(root, visitor);
                        return;
                    }
                    // Passing regular-file attributes for a non-empty directory makes Files.deleteIfExists throw DirectoryNotEmptyException inside visitFile.
                    java.nio.file.attribute.BasicFileAttributes fakeRegular = new java.nio.file.attribute.BasicFileAttributes() {
                        @Override public java.nio.file.attribute.FileTime lastModifiedTime() { return regularAttrs.lastModifiedTime(); }
                        @Override public java.nio.file.attribute.FileTime lastAccessTime() { return regularAttrs.lastAccessTime(); }
                        @Override public java.nio.file.attribute.FileTime creationTime() { return regularAttrs.creationTime(); }
                        @Override public boolean isRegularFile() { return true; }
                        @Override public boolean isDirectory() { return false; }
                        @Override public boolean isSymbolicLink() { return false; }
                        @Override public boolean isOther() { return false; }
                        @Override public long size() { return 0L; }
                        @Override public Object fileKey() { return null; }
                    };
                    visitor.visitFile(fakeFile, fakeRegular);
                    visitor.visitFile(realOrphan, Files.readAttributes(realOrphan, java.nio.file.attribute.BasicFileAttributes.class));
                })
        ).isInstanceOfSatisfying(AssertionError.class, err -> {
            assertThat(err).hasMessageContaining("primary visitFile delete failure");
            assertThat(err.getSuppressed()).anyMatch(s -> s instanceof java.nio.file.DirectoryNotEmptyException);
        });
        assertThat(realOrphan).doesNotExist();

        // Rollback discardPrepared with 2 PreparedPlans: 1st discard throws Error, 2nd discard still runs,
        // and 1st discard failure is attached to primary Error via addSuppressed (kills M-DISCARD-SUPPRESSED).
        Path discardRoot = tempDir.resolve("data-discard-suppressed");
        StorageRoots discardRoots = new StorageRoots(discardRoot.resolve("artifacts"), discardRoot.resolve("outputs"));
        Files.createDirectories(discardRoots.attachments());
        long t0 = java.time.Instant.parse("2026-11-20T00:00:00Z").toEpochMilli();
        String id1 = String.format("%048x", 101);
        String id2 = String.format("%048x", 102);
        String rowBody1 = "{\"id\":\"" + id1 + "\",\"kind\":\"command\",\"state\":\"completed\""
            + ",\"createdAt\":" + t0 + ",\"startedAt\":" + (t0 + 100) + ",\"finishedAt\":" + (t0 + 200)
            + ",\"targetId\":\"prod-web-1\",\"targetRevision\":\"" + "a".repeat(64) + "\",\"profile\":\"ops\""
            + ",\"decision\":{\"decision\":\"approval_required\"},\"operation\":{\"command\":\"uname -a\"}"
            + ",\"result\":{\"execution\":{\"reason\":\"exit\",\"remoteState\":\"exited\",\"exitCode\":0,\"cleanupComplete\":true}}}";
        String rowBody2 = rowBody1.replace(id1, id2);
        io.github.jaeseongs95.opermand.migrate.source.LegacySource twoRowSource = new io.github.jaeseongs95.opermand.migrate.source.LegacySource() {
            @Override public String fileName() { return "operations.sqlite"; }
            @Override public void forEachRow(RowSink sink) {
                sink.accept(new io.github.jaeseongs95.opermand.migrate.source.LegacyRow("operations.sqlite", id1, "req-key-discard-0001-" + id1, rowBody1, null));
                sink.accept(new io.github.jaeseongs95.opermand.migrate.source.LegacyRow("operations.sqlite", id2, "req-key-discard-0002-" + id2, rowBody2, null));
            }
        };
        java.util.concurrent.atomic.AtomicInteger discardCalls = new java.util.concurrent.atomic.AtomicInteger();
        io.github.jaeseongs95.opermand.migrate.target.HistoryWriter discardWriter = new io.github.jaeseongs95.opermand.migrate.target.HistoryWriter(
            new io.github.jaeseongs95.opermand.migrate.target.HistoryWriter.StoreAdapter() {
                @Override
                public io.github.jaeseongs95.opermand.store.journal.PreparedImportAttachments prepareInput(io.github.jaeseongs95.opermand.domain.operation.OperationInput in) {
                    return io.github.jaeseongs95.opermand.store.journal.PreparedImportAttachments.empty();
                }

                @Override
                public void discard(io.github.jaeseongs95.opermand.store.journal.PreparedImportAttachments prepared) {
                    if (discardCalls.incrementAndGet() == 1) {
                        throw new AssertionError("first discard boom");
                    }
                }

                @Override
                public io.github.jaeseongs95.opermand.domain.operation.Operation accept(
                    io.github.jaeseongs95.opermand.domain.operation.NewOperation spec,
                    io.github.jaeseongs95.opermand.domain.operation.Admission admission,
                    OperationId id,
                    java.time.Instant at
                ) {
                    throw new AssertionError("primary write tx boom");
                }

                @Override
                public Optional<io.github.jaeseongs95.opermand.domain.operation.Operation> claim(
                    OperationId id,
                    long expectedVersion,
                    io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits limits,
                    java.time.Instant at
                ) {
                    return Optional.empty();
                }

                @Override
                public io.github.jaeseongs95.opermand.domain.operation.Operation save(
                    io.github.jaeseongs95.opermand.domain.operation.Operation next,
                    long expectedVersion
                ) {
                    return next;
                }
            }
        );
        MigrationInput discardInput = new MigrationInput(directory, List.of(twoRowSource), translator, List.of(), Map.of(), 10, new MigrationReport(MigrationReport.Mode.IMPORT));
        PlatformTransactionManager discardTx = writingTxManager(() -> { });
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            new ImportRunner(discardInput, () -> { }, new EmptyHistory(), discardWriter, discardTx, discardRoots)
                .run(new DefaultApplicationArguments())
        ).isInstanceOfSatisfying(AssertionError.class, err -> {
            assertThat(err).hasMessageContaining("primary write tx boom");
            assertThat(err.getSuppressed()).anySatisfy(sup ->
                assertThat(sup).isInstanceOf(AssertionError.class).hasMessage("first discard boom"));
        });
        assertThat(discardCalls.get()).isEqualTo(2);
    }

    private static ImportRunner createRollbackImportRunner(Path legacyDir, StorageRoots roots, MigrationReport report) {
        LegacyDirectory directory = new LegacyDirectory(legacyDir);
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
        // Intentional fingerprint mismatch so requireSourcesUnchanged() throws inside the transaction
        MigrationInput input = new MigrationInput(directory, List.of(), translator, List.of(), Map.of("operations.sqlite", "stale"), 10, report);
        PlatformTransactionManager txManager = writingTxManager(() -> {
            try {
                Files.writeString(roots.attachments().resolve("orphan-from-this-run.bin"), "tmp", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        return new ImportRunner(input, () -> { }, new EmptyHistory(), null, txManager, roots);
    }

    private static DryRunRunner createCorruptHistoryDryRunner(
        LegacyDirectory directory,
        LegacyTranslator translator,
        MigrationReport dryReport
    ) {
        MigrationInput dryInput = new MigrationInput(directory, List.of(), translator, List.of(), Map.of(), 10, dryReport);
        return new DryRunRunner(dryInput, new ExistingHistory() {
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
    }

    private static PlatformTransactionManager writingTxManager(Runnable onBegin) {
        return new PlatformTransactionManager() {
            @Override
            public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                onBegin.run();
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(@NonNull TransactionStatus status) {
                // Not reached on failure.
            }

            @Override
            public void rollback(@NonNull TransactionStatus status) {
                // Simulated rollback.
            }
        };
    }

    private static boolean isDirectoryReadDenied(Path dir) {
        try (var stream = Files.newDirectoryStream(dir)) {
            var iterator = stream.iterator();
            if (iterator.hasNext()) {
                return iterator.next() == null;
            }
            return false;
        } catch (IOException | DirectoryIteratorException denied) {
            return true;
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(link, target);
    }
}
