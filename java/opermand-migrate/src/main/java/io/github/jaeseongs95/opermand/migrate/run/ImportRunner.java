package io.github.jaeseongs95.opermand.migrate.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.migrate.plan.ImportPlan;
import io.github.jaeseongs95.opermand.migrate.plan.Translation;
import io.github.jaeseongs95.opermand.migrate.report.MigrationReport;
import io.github.jaeseongs95.opermand.migrate.source.LegacySource;
import io.github.jaeseongs95.opermand.migrate.target.ExistingHistory;
import io.github.jaeseongs95.opermand.migrate.target.HistoryWriter;
import io.github.jaeseongs95.opermand.migrate.target.TargetSchema;
import io.github.jaeseongs95.opermand.store.StorageRoots;

/**
 * The second half of a real run: the schema, the checks against the store, and then every write in one transaction. The transaction is the whole guarantee of "all or
 * nothing": any failure while writing, a store constraint or a 2.x file that changed while it was read, rolls back every row of this run (a previous run's rows stay: they were
 * committed by that run) and cleans up any newly written encrypted attachment files from this rolled-back run.
 */
public final class ImportRunner implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ImportRunner.class);

    private final MigrationInput input;
    private final TargetSchema schema;
    private final ExistingHistory existing;
    private final HistoryWriter writer;
    private final PlatformTransactionManager transactions;
    private final StorageRoots roots;

    @FunctionalInterface
    interface AttachmentWalker {
        void walk(Path root, FileVisitor<? super Path> visitor) throws IOException;
    }

    public ImportRunner(MigrationInput input, TargetSchema schema, ExistingHistory existing, HistoryWriter writer, PlatformTransactionManager transactions, StorageRoots roots) {
        this.input = input;
        this.schema = schema;
        this.existing = existing;
        this.writer = writer;
        this.transactions = transactions;
        this.roots = roots;
    }

    @Override
    public void run(@NonNull ApplicationArguments arguments) {
        runWithWalker(Files::walkFileTree);
    }

    void runWithWalker(AttachmentWalker walker) {
        MigrationReport report = input.report();
        Set<Path> attachmentsBefore;
        try {
            attachmentsBefore = snapshotAttachmentFiles(walker);
        } catch (RuntimeException e) {
            report.error("the migration could not inspect existing attachments safely: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return;
        }
        List<HistoryWriter.PreparedPlan> preparedPlans = new ArrayList<>();
        boolean committed = false;
        try {
            schema.ensureCurrent();
            Set<String> alreadyMoved = new TargetCheck(existing, report).check(input);
            if (report.hasIssues()) {
                return;
            }
            prepareAll(alreadyMoved, preparedPlans);
            Tally tally = new Tally();
            new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                for (HistoryWriter.PreparedPlan prepared : preparedPlans) {
                    writer.write(prepared);
                    tally.add(prepared.plan());
                }
                requireSourcesUnchanged();
            });
            committed = true;
            report.imported(tally.written, tally.unknown);
        } catch (RuntimeException | Error e) {
            if (!committed) {
                discardPrepared(preparedPlans, e);
                cleanupNewAttachments(attachmentsBefore, walker, e);
            }
            if (e instanceof Error error) {
                throw error;
            }
            if (committed) {
                report.error("the migration committed to the database, but post-commit reporting failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            } else {
                report.error("the migration failed and every write of this run was rolled back: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }

    private void prepareAll(Set<String> alreadyMoved, List<HistoryWriter.PreparedPlan> preparedPlans) {
        Set<String> seen = new HashSet<>();
        for (LegacySource source : input.sources()) {
            source.forEachRow(row -> {
                if (input.translator().translate(row) instanceof Translation.Import(ImportPlan plan)) {
                    if (seen.add(plan.id().value()) && !alreadyMoved.contains(plan.id().value())) {
                        preparedPlans.add(writer.prepare(plan));
                    }
                }
            });
        }
    }

    private void discardPrepared(List<HistoryWriter.PreparedPlan> preparedPlans, Throwable primary) {
        for (HistoryWriter.PreparedPlan prepared : preparedPlans) {
            try {
                writer.discard(prepared);
            } catch (RuntimeException | Error ex) {
                primary.addSuppressed(ex);
                LOG.warn("Best-effort discard of prepared migration attachments failed for {}", prepared.plan().id().value(), ex);
            }
        }
    }

    private void requireSourcesUnchanged() {
        if (!input.directory().fingerprints().equals(input.fingerprints())) {
            throw new IllegalStateException("a 2.x journal changed while the migration read it (is the 2.x service running?)");
        }
    }

    private Set<Path> snapshotAttachmentFiles(AttachmentWalker walker) {
        Path attachments = roots.attachments();
        Set<Path> files = new HashSet<>();
        try {
            Path safeAttachments = io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.validateNoLinkOrReparseInChain(attachments);
            if (!Files.exists(safeAttachments, LinkOption.NOFOLLOW_LINKS)) {
                return Set.of();
            }
            io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.defaultVault().requireDirectoryNonLink(safeAttachments);
            walker.walk(safeAttachments, new SimpleFileVisitor<>() {
                @Override
                public @NonNull FileVisitResult preVisitDirectory(@NonNull Path dir, @NonNull BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || attrs.isOther()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NonNull FileVisitResult visitFile(@NonNull Path file, @NonNull BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther()) {
                        files.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NonNull FileVisitResult visitFileFailed(@NonNull Path file, @NonNull IOException exc) throws IOException {
                    throw exc;
                }
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to snapshot attachment files under " + attachments, ex);
        }
        return files;
    }

    private void cleanupNewAttachments(Set<Path> before, AttachmentWalker walker, Throwable primary) {
        Path attachments = roots.attachments();
        try {
            Path safeAttachments = io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.validateNoLinkOrReparseInChain(attachments);
            if (!Files.exists(safeAttachments, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.defaultVault().requireDirectoryNonLink(safeAttachments);
            walker.walk(safeAttachments, new SimpleFileVisitor<>() {
                @Override
                public @NonNull FileVisitResult preVisitDirectory(@NonNull Path dir, @NonNull BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || attrs.isOther()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NonNull FileVisitResult visitFile(@NonNull Path candidate, @NonNull BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther() && !before.contains(candidate)) {
                        try {
                            Files.deleteIfExists(candidate);
                        } catch (IOException | RuntimeException | Error ex) {
                            primary.addSuppressed(ex);
                            LOG.warn("Best-effort rollback attachment cleanup failed for {}", candidate, ex);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NonNull FileVisitResult visitFileFailed(@NonNull Path file, @NonNull IOException exc) {
                    primary.addSuppressed(exc);
                    LOG.warn("Best-effort rollback attachment cleanup skipped unreadable path {}", file, exc);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException | Error ex) {
            primary.addSuppressed(ex);
            LOG.warn("Best-effort rollback attachment cleanup failed under {}", attachments, ex);
        }
    }

    /** The count of what this run wrote. */
    private static final class Tally {

        private int written;
        private int unknown;

        void add(ImportPlan plan) {
            written++;
            if (plan.finalState() == OperationState.UNKNOWN) {
                unknown++;
            }
        }
    }
}
