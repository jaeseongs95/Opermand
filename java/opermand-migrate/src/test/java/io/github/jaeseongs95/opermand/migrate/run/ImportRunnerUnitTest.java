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
import java.nio.file.Files;
import java.nio.file.Path;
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
}
