package io.github.jaeseongs95.opermand.migrate.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.migrate.source.InventoryEntry.Classification;
import io.github.jaeseongs95.opermand.migrate.source.SourceUnusableException.Problem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class MigrateSourceUnitTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3592")
    @Test
    @DisplayName("LegacyDirectory rejects non-directories and classifies all known and unrecognized directory entries")
    void legacyDirectoryInventoryAndValidation(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("not-a-dir");
        Files.writeString(file, "x", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> new LegacyDirectory(file))
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_A_DIRECTORY));

        Path dir = tempDir.resolve("legacy");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("orphans"), "", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("maintenance.sqlite"), "", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("capacity.sqlite"), "", StandardCharsets.UTF_8);
        Files.createDirectories(dir.resolve("command-outputs"));
        Files.writeString(dir.resolve("a".repeat(48) + ".json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("extra.txt"), "x", StandardCharsets.UTF_8);

        LegacyDirectory legacy = new LegacyDirectory(dir);
        List<InventoryEntry> inventory = legacy.inventory();
        assertThat(inventory).anySatisfy(e -> {
            assertThat(e.name()).isEqualTo("orphans");
            assertThat(e.classification()).isEqualTo(Classification.NOT_MIGRATED);
        });
        assertThat(inventory).anySatisfy(e -> {
            assertThat(e.name()).isEqualTo("extra.txt");
            assertThat(e.classification()).isEqualTo(Classification.UNRECOGNIZED);
        });

        SourceUnusableException withCause = new SourceUnusableException(Problem.UNREADABLE, "boom", new RuntimeException("io"));
        assertThat(withCause.problem()).isEqualTo(Problem.UNREADABLE);
        assertThat(withCause.getCause()).hasMessage("io");

        // Directory in place of operations.sqlite causes fingerprint read failure (UNREADABLE)
        Path badFpDir = tempDir.resolve("bad-fp");
        Files.createDirectories(badFpDir.resolve("operations.sqlite"));
        assertThatThrownBy(() -> new LegacyDirectory(badFpDir).fingerprints())
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNREADABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3593")
    @Test
    @DisplayName("LegacyDirectory refuses linked source directories and linked ancestors (NTFS junction on Windows, symlink on POSIX)")
    void legacyDirectoryRefusesLinkedDirectories(@TempDir Path tempDir) throws Exception {
        Path externalDir = Files.createDirectories(tempDir.resolve("external-legacy"));
        Files.writeString(externalDir.resolve("extra.txt"), "external", StandardCharsets.UTF_8);
        Path linkedRoot = createDirectoryLink(tempDir.resolve("linked-legacy"), externalDir);
        try {
            assertThatThrownBy(() -> new LegacyDirectory(linkedRoot))
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_A_DIRECTORY));
        } finally {
            Files.deleteIfExists(linkedRoot);
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(link, target);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3594")
    @Test
    @DisplayName("SqliteFile rejects non-regular files, sidecar journals, unreadable databases, and missing schemas")
    void sqliteFileSafetyAndSchemaChecks(@TempDir Path tempDir) throws Exception {
        Path dir = tempDir.resolve("folder.sqlite");
        Files.createDirectories(dir);
        assertThatThrownBy(() -> {
            try (SqliteFile opened = SqliteFile.openReadOnly(dir)) {
                org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject directory %s, got %s", dir, opened.name());
            }
        })
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNSAFE_FILE));

        Path walDb = tempDir.resolve("with-wal.sqlite");
        Files.writeString(walDb, "", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("with-wal.sqlite-wal"), "pending", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> {
            try (SqliteFile opened = SqliteFile.openReadOnly(walDb)) {
                org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject non-quiescent database %s, got %s", walDb, opened.name());
            }
        })
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_QUIESCENT));

        Path corrupt = tempDir.resolve("corrupt.sqlite");
        Files.writeString(corrupt, "definitely not a sqlite database header", StandardCharsets.UTF_8);
        try (SqliteFile sf = SqliteFile.openReadOnly(corrupt)) {
            assertThat(sf.name()).isEqualTo("corrupt.sqlite");
            assertThatThrownBy(() -> sf.columnsOf("operations"))
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNREADABLE));
        }

        Path validDb = tempDir.resolve("schema-check.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + validDb.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE partial (id TEXT)");
        }
        try (SqliteFile sf = SqliteFile.openReadOnly(validDb)) {
            assertThatThrownBy(() -> sf.requireColumns("nonexistent", Set.of("id")))
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNSUPPORTED_SCHEMA));
            assertThatThrownBy(() -> sf.requireColumns("partial", Set.of("id", "body")))
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNSUPPORTED_SCHEMA));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3595")
    @Test
    @DisplayName("LegacyRow, OperationsTableSource, and RequestJournalSource handle empty ids, null bodies, schema versions, and missing request_key")
    void sourcesAndLegacyRowBoundaries(@TempDir Path tempDir) throws Exception {
        // RequestJournalSource without request_key column + rows with empty id and null body
        Path reqDb = tempDir.resolve("command-automation.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + reqDb.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE requests (id TEXT, digest TEXT, body BLOB)");
            st.execute("INSERT INTO requests VALUES (NULL, 'd1', X'7B7D')");
            st.execute("INSERT INTO requests VALUES ('', 'd2', X'7B7D')");
            st.execute("INSERT INTO requests VALUES ('id-null-body', 'd3', NULL)");
            st.execute("INSERT INTO requests VALUES ('id-ok', 'd4', X'7B7D')");
        }
        List<LegacyRow> rows = new ArrayList<>();
        new RequestJournalSource(reqDb).forEachRow(rows::add);
        assertThat(rows).hasSize(4);
        assertThat(rows.get(0).readable()).isFalse();
        assertThat(rows.get(0).reference()).isEqualTo("command-automation.sqlite#(no id)");
        assertThat(rows.get(1).readable()).isFalse();
        assertThat(rows.get(2).readable()).isFalse();
        assertThat(rows.get(2).problem()).contains("body column is empty");
        assertThat(rows.get(2).reference()).isEqualTo("command-automation.sqlite#id-null-body");
        assertThat(rows.get(3).readable()).isTrue();
        assertThat(rows.get(3).body()).isEqualTo("{}");

        // OperationsTableSource with wrong schema version
        Path opsDb = tempDir.resolve("operations.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + opsDb.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE operation_schema (version INTEGER)");
            st.execute("CREATE TABLE operations (id TEXT, request_key TEXT, body BLOB)");
            st.execute("INSERT INTO operation_schema VALUES (2)");
        }
        assertThatThrownBy(() -> new OperationsTableSource(opsDb).forEachRow(_ -> { }))
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNSUPPORTED_SCHEMA));

        // OperationsTableSource with empty operation_schema table (0 rows)
        Path emptySchemaDb = tempDir.resolve("operations-empty-schema.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + emptySchemaDb.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE operation_schema (version INTEGER)");
            st.execute("CREATE TABLE operations (id TEXT, request_key TEXT, body BLOB)");
        }
        assertThatThrownBy(() -> new OperationsTableSource(emptySchemaDb).forEachRow(_ -> { }))
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNSUPPORTED_SCHEMA));

        // LegacyDirectory.fingerprints rejects non-regular directory entries masquerading as a journal file
        Path badDir = Files.createDirectories(tempDir.resolve("bad-journal-dir"));
        Files.createDirectory(badDir.resolve("operations.sqlite"));
        LegacyDirectory legacyDir = new LegacyDirectory(badDir);
        assertThatThrownBy(legacyDir::fingerprints)
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNREADABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3596")
    @Test
    @org.junit.jupiter.api.Tag("fs-links")
    @DisplayName("LegacyDirectory.fingerprints refuses symbolic-link journal files before hashing")
    void legacyDirectoryFingerprintsRefusesSymlinkedJournalFile(@TempDir Path tempDir) throws Exception {
        Path externalSecret = Files.writeString(tempDir.resolve("outside.sqlite"), "external-bytes");
        Path legacyDirPath = Files.createDirectories(tempDir.resolve("linked-journal-dir"));
        Files.createSymbolicLink(legacyDirPath.resolve("operations.sqlite"), externalSecret);

        LegacyDirectory legacyDir = new LegacyDirectory(legacyDirPath);
        assertThatThrownBy(legacyDir::fingerprints)
            .isInstanceOf(SourceUnusableException.class)
            .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.UNREADABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3597")
    @Test
    @DisplayName("SqliteFile resolves normalized filename and rejects regular or linked sidecars when opened via a dot path")
    void sqliteFileResolvesNormalizedFilenameAndRejectsSidecarsViaDotPath(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("dot-check.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items (id TEXT)");
        }
        Path dotPath = dbPath.resolve(".");
        try (SqliteFile sf = SqliteFile.openReadOnly(dotPath)) {
            assertThat(sf.name()).isEqualTo("dot-check.sqlite");
            assertThat(sf.columnsOf("items")).contains("id");
        }

        for (String suffix : List.of("-wal", "-journal", "-shm")) {
            Path sidecar = tempDir.resolve("dot-check.sqlite" + suffix);
            Files.writeString(sidecar, "pending", StandardCharsets.UTF_8);
            try {
                assertThatThrownBy(() -> {
                    try (SqliteFile opened = SqliteFile.openReadOnly(dotPath)) {
                        org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject non-quiescent database %s, got %s", dotPath, opened.name());
                    }
                })
                    .isInstanceOf(SourceUnusableException.class)
                    .satisfies(ex -> {
                        SourceUnusableException sue = (SourceUnusableException) ex;
                        assertThat(sue.problem()).isEqualTo(Problem.NOT_QUIESCENT);
                        assertThat(sue.getMessage()).contains("dot-check.sqlite").contains(suffix);
                    });
            } finally {
                Files.deleteIfExists(sidecar);
            }
        }

        Path externalDir = Files.createDirectories(tempDir.resolve("external-sidecar"));
        Path linkedSidecar = createDirectoryLink(tempDir.resolve("dot-check.sqlite-wal"), externalDir);
        try {
            assertThatThrownBy(() -> {
                try (SqliteFile opened = SqliteFile.openReadOnly(dotPath)) {
                    org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject linked sidecar %s, got %s", dotPath, opened.name());
                }
            })
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_QUIESCENT));
        } finally {
            Files.deleteIfExists(linkedSidecar);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3598")
    @Test
    @org.junit.jupiter.api.Tag("fs-links")
    @DisplayName("SqliteFile rejects symlinked and dangling symlinked sidecars when opened via a dot path")
    void sqliteFileRejectsSymlinkedAndDanglingSidecarsViaDotPath(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("dot-symlink.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath().toString().replace('\\', '/'));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items (id TEXT)");
        }
        Path dotPath = dbPath.resolve(".");

        Path externalTarget = Files.writeString(tempDir.resolve("outside-sidecar"), "data", StandardCharsets.UTF_8);
        Path symlinkWal = Files.createSymbolicLink(tempDir.resolve("dot-symlink.sqlite-wal"), externalTarget);
        try {
            assertThatThrownBy(() -> {
                try (SqliteFile opened = SqliteFile.openReadOnly(dotPath)) {
                    org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject symlinked WAL sidecar %s, got %s", dotPath, opened.name());
                }
            })
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_QUIESCENT));
        } finally {
            Files.deleteIfExists(symlinkWal);
        }

        Path danglingJournal = Files.createSymbolicLink(tempDir.resolve("dot-symlink.sqlite-journal"), tempDir.resolve("missing-target"));
        try {
            assertThatThrownBy(() -> {
                try (SqliteFile opened = SqliteFile.openReadOnly(dotPath)) {
                    org.assertj.core.api.Assertions.fail("Expected openReadOnly to reject dangling journal symlink %s, got %s", dotPath, opened.name());
                }
            })
                .isInstanceOf(SourceUnusableException.class)
                .satisfies(ex -> assertThat(((SourceUnusableException) ex).problem()).isEqualTo(Problem.NOT_QUIESCENT));
        } finally {
            Files.deleteIfExists(danglingJournal);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3599")
    @Test
    @DisplayName("SqliteFile opens databases whose path contains percent and fragment characters via URI encoding")
    void sqliteFileOpensPathsWithUriSpecialCharacters(@TempDir Path tempDir) throws Exception {
        Path specialDir = Files.createDirectories(tempDir.resolve("dir%25#frag"));
        Path dbPath = specialDir.resolve("legacy#1%20.sqlite");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toUri().toASCIIString());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items (id TEXT)");
        }
        try (SqliteFile sf = SqliteFile.openReadOnly(dbPath)) {
            assertThat(sf.name()).isEqualTo("legacy#1%20.sqlite");
            assertThat(sf.columnsOf("items")).contains("id");
        }
    }
}
