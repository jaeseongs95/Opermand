package io.github.jaeseongs95.opermand.store.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.github.jaeseongs95.opermand.store.sql.SqlBuilder.Database;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Behavioral and boundary tests for {@link SqlBuilder#translateMigrationDdl} covering lexical handling of quoted strings,
 * line and block comments, timestamp precision syntax, reserved column quoting, and leading-comment ALTER TABLE rewriting.
 */
@VeridgerKind("UNIT")
class SqlBuilderDdlTranslationTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4155")
    @Test
    @DisplayName("Instance translateMigrationDdl resolves the DataSource dialect and rewrites statements")
    void instanceTranslateMigrationDdlUsesConnectedDialect() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        Connection connection = Mockito.mock(Connection.class);
        DatabaseMetaData meta = Mockito.mock(DatabaseMetaData.class);
        Mockito.when(dataSource.getConnection()).thenReturn(connection);
        Mockito.when(connection.getMetaData()).thenReturn(meta);
        Mockito.when(meta.getDatabaseProductName()).thenReturn("Microsoft SQL Server");

        SqlBuilder builder = new SqlBuilder(dataSource);
        String translated = builder.translateMigrationDdl("ALTER TABLE demo ADD COLUMN scope TIMESTAMP(6) NOT NULL");

        assertThat(translated).isEqualTo("ALTER TABLE demo ADD [scope] DATETIME2(6) NOT NULL");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4156")
    @Test
    @DisplayName("Preserves single-quoted strings, double-quoted identifiers, escaped quotes, and comments untouched")
    void preservesLiteralsEscapedQuotesAndComments() {
        String sql = """
                CREATE TABLE _t1 (
                  -- position scope timestamp(6) inside line comment
                  /* block * comment with position and timestamp(6) */
                  note VARCHAR(64) DEFAULT 'it''s a timestamp(6) position',
                  "quoted""col" VARCHAR(16),
                  ratio INTEGER CHECK (10 / 2 - 1 > 0),
                  position INTEGER,
                  scope VARCHAR(32)
                )""";

        String mysql = SqlBuilder.translateMigrationDdl(Database.MYSQL, sql);
        assertThat(mysql)
                .contains("-- position scope timestamp(6) inside line comment")
                .contains("/* block * comment with position and timestamp(6) */")
                .contains("'it''s a timestamp(6) position'")
                .contains("\"quoted\"\"col\"")
                .contains("10 / 2 - 1 > 0")
                .contains("`position` INTEGER")
                .contains("`scope` VARCHAR(32)");

        String oracle = SqlBuilder.translateMigrationDdl(Database.ORACLE, sql);
        assertThat(oracle)
                .contains("\"POSITION\" INTEGER")
                .contains("\"SCOPE\" VARCHAR(32)");

        String pg = SqlBuilder.translateMigrationDdl(Database.POSTGRESQL, sql);
        assertThat(pg)
                .contains("\"position\" INTEGER")
                .contains("\"scope\" VARCHAR(32)");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4157")
    @Test
    @DisplayName("Handles unterminated quotes, comments at EOF, and trailing hyphen or slash characters safely")
    void handlesUnterminatedLexicalConstructsAtEndOfInput() {
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 'unterminated"))
                .isEqualTo("SELECT 'unterminated");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 1 -- eof line comment without newline"))
                .isEqualTo("SELECT 1 -- eof line comment without newline");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 1 /* unclosed block comment"))
                .isEqualTo("SELECT 1 /* unclosed block comment");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 1 /* trailing star *"))
                .isEqualTo("SELECT 1 /* trailing star *");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 1 -"))
                .isEqualTo("SELECT 1 -");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MYSQL, "SELECT 1 /"))
                .isEqualTo("SELECT 1 /");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4158")
    @Test
    @DisplayName("Translates bare TIMESTAMP and TIMESTAMP(6) while preserving other parenthesized timestamp forms")
    void handlesTimestampPrecisionAndParenthesesBoundaries() {
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP   (6) NOT NULL"))
                .isEqualTo("created_at DATETIME2(6) NOT NULL");
        assertThat(SqlBuilder.translateMigrationDdl(Database.MARIADB, "created_at TIMESTAMP NOT NULL"))
                .isEqualTo("created_at DATETIME(6) NOT NULL");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP"))
                .isEqualTo("created_at DATETIME2(6)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP   "))
                .isEqualTo("created_at DATETIME2(6)   ");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP (3)"))
                .isEqualTo("created_at TIMESTAMP (3)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP(6"))
                .isEqualTo("created_at TIMESTAMP(6");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "created_at TIMESTAMP(6x"))
                .isEqualTo("created_at TIMESTAMP(6x");
        assertThat(SqlBuilder.translateMigrationDdl(Database.POSTGRESQL, "created_at TIMESTAMP(6)"))
                .isEqualTo("created_at TIMESTAMP(6)");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4159")
    @Test
    @DisplayName("Rewrites ALTER TABLE ADD COLUMN past leading whitespace, line comments, and block comments")
    void rewritesAlterAddColumnPastLeadingTrivia() {
        String withTrivia = """
                  -- leading line comment
                  /* leading * block comment */
                  ALTER TABLE events ADD COLUMN occurred_at TIMESTAMP(6) NOT NULL  \
                """;

        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, withTrivia))
                .isEqualTo("""
                  -- leading line comment
                  /* leading * block comment */
                  ALTER TABLE events ADD (occurred_at TIMESTAMP(6) NOT NULL)\
                """);
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, withTrivia))
                .isEqualTo("""
                  -- leading line comment
                  /* leading * block comment */
                  ALTER TABLE events ADD occurred_at DATETIME2(6) NOT NULL\
                """);
        assertThat(SqlBuilder.translateMigrationDdl(Database.H2, withTrivia))
                .isEqualTo(withTrivia);

        // Leading trivia edge cases in skipLeadingWhitespaceAndComments: EOF inside comments, single '-' or '/', whitespace-only
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "   ")).isEqualTo("   ");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "-- comment at eof")).isEqualTo("-- comment at eof");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "/* unclosed")).isEqualTo("/* unclosed");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "/* star *")).isEqualTo("/* star *");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "-1")).isEqualTo("-1");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "/1")).isEqualTo("/1");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "-")).isEqualTo("-");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "/")).isEqualTo("/");

        assertThat(SqlBuilder.generateHistoryTimestampType(Database.SQLSERVER)).isEqualTo("DATETIME2(6)");
        for (Database db : Database.values()) {
            assertThat(SqlBuilder.generateHistoryTimestampType(db)).isEqualTo(SqlDataType.TIMESTAMP.forDatabase(db));
            assertThat(SqlBuilder.generateLongText(db)).isEqualTo(SqlDataType.LONG_TEXT.forDatabase(db));
            assertThat(SqlDataType.TIMESTAMP_6.forDatabase(db)).isNotBlank();
            assertThat(SqlDataType.OVERSIZED_VARCHAR.forDatabase(db, "VARCHAR(4096)")).isNotBlank();
        }
        assertThat(SqlDataType.OVERSIZED_VARCHAR.forDatabase(Database.ORACLE)).isEqualTo("CLOB");
        assertThat(SqlDataType.OVERSIZED_VARCHAR.forDatabase(Database.POSTGRESQL)).isNull();
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "remote_path VARCHAR(4096)")).isEqualTo("remote_path CLOB");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "CHECK (CHAR_LENGTH(name) >= 1)"))
                .isEqualTo("CHECK (LENGTH(name) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "CHECK (CHAR_LENGTH(name) >= 1)"))
                .isEqualTo("CHECK (LEN(name) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHECK (CHAR_LENGTH(name) >= 1)"))
                .isEqualTo("CHECK (CHARACTER_LENGTH(name USING CODEUNITS32) >= 1)");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4160")
    @Test
    @DisplayName("Generates catalog index-existence queries with two bound placeholders for all seven database dialects")
    void rendersIndexExistsQueryAcrossAllSevenDialects() {
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.ORACLE))
                .isEqualTo("SELECT COUNT(*) FROM user_indexes WHERE LOWER(table_name) = ? AND LOWER(index_name) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.DB2))
                .isEqualTo("SELECT COUNT(*) FROM syscat.indexes WHERE tabschema = CURRENT SCHEMA AND LOWER(tabname) = ? AND LOWER(indname) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.H2))
                .isEqualTo("SELECT COUNT(*) FROM information_schema.indexes WHERE table_schema = CURRENT_SCHEMA AND LOWER(table_name) = ? AND LOWER(index_name) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.POSTGRESQL))
                .isEqualTo("SELECT COUNT(*) FROM pg_indexes WHERE schemaname = CURRENT_SCHEMA() AND LOWER(tablename) = ? AND LOWER(indexname) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.MARIADB))
                .isEqualTo("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND LOWER(table_name) = ? AND LOWER(index_name) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.MYSQL))
                .isEqualTo("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND LOWER(table_name) = ? AND LOWER(index_name) = ?");
        assertThat(SqlBuilder.generateIndexExistsQuery(Database.SQLSERVER))
                .isEqualTo("SELECT COUNT(*) FROM sys.indexes i JOIN sys.tables t ON t.object_id = i.object_id WHERE t.schema_id = SCHEMA_ID() AND LOWER(t.name) = ? AND LOWER(i.name) = ?");
        for (Database db : Database.values()) {
            long placeholders = SqlBuilder.generateIndexExistsQuery(db).chars().filter(c -> c == '?').count();
            assertThat(placeholders).as(db.name()).isEqualTo(2L);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4161")
    @Test
    @DisplayName("Handles VARCHAR length threshold boundaries, whitespace before parens, and nested/quoted/unclosed CHAR_LENGTH calls")
    void handlesVarcharThresholdCharLengthAndParenthesisEdgeCases() {
        // Exact VARCHAR threshold boundary at 4000 vs 4001 and invalid/non-numeric/overflowing length tokens
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(4000)"))
                .isEqualTo("col VARCHAR(4000)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(4001)"))
                .isEqualTo("col CLOB");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR   (4096)"))
                .isEqualTo("col CLOB");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "col VARCHAR(4001)"))
                .isEqualTo("col VARCHAR(4001)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "col VARCHAR(4001)"))
                .isEqualTo("col VARCHAR(4001)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.POSTGRESQL, "col VARCHAR(4001)"))
                .isEqualTo("col VARCHAR(4001)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR()"))
                .isEqualTo("col VARCHAR()");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(   )"))
                .isEqualTo("col VARCHAR(   )");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(MAX)"))
                .isEqualTo("col VARCHAR(MAX)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(-10)"))
                .isEqualTo("col VARCHAR(-10)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(9999999999)"))
                .isEqualTo("col VARCHAR(9999999999)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "CAST(col AS VARCHAR)"))
                .isEqualTo("CAST(col AS VARCHAR)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "col VARCHAR(4096"))
                .isEqualTo("col VARCHAR(4096");

        // CHAR_LENGTH without parens, trailing whitespace to EOF, whitespace before parens, nested parens, escaped quotes, and unclosed parens/quotes
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "SELECT char_length FROM metrics"))
                .isEqualTo("SELECT char_length FROM metrics");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "SELECT char_length   "))
                .isEqualTo("SELECT char_length   ");
        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, "CHECK (CHAR_LENGTH   (name) >= 1)"))
                .isEqualTo("CHECK (LENGTH   (name) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, "CHECK (CHAR_LENGTH   (name) >= 1)"))
                .isEqualTo("CHECK (LEN   (name) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHECK (CHAR_LENGTH   (name) >= 1)"))
                .isEqualTo("CHECK (CHARACTER_LENGTH(name USING CODEUNITS32) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHECK (CHAR_LENGTH(COALESCE(\"a\"\"b)\", 'c'')d')) >= 1)"))
                .isEqualTo("CHECK (CHARACTER_LENGTH(COALESCE(\"a\"\"b)\", 'c'')d') USING CODEUNITS32) >= 1)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHAR_LENGTH(name"))
                .isEqualTo("CHAR_LENGTH(name");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHAR_LENGTH('unterminated"))
                .isEqualTo("CHAR_LENGTH('unterminated");
        assertThat(SqlBuilder.translateMigrationDdl(Database.DB2, "CHAR_LENGTH('closed-at-eof'"))
                .isEqualTo("CHAR_LENGTH('closed-at-eof'");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4162")
    @Test
    @DisplayName("Splits nullable UNIQUE constraints for SQL Server and Db2 across quoted NOT NULL columns, table clauses, and malformed fragments")
    void splitsNullableUniqueConstraintsAndHandlesTableClausesAndQuotedColumns() {
        String mixed = """
                CREATE TABLE t_quoted (
                  "col_a" INT NOT  NULL,
                  `col_b` INT NOT
                  NULL,
                  [col_c] INT NOT NULL,
                  x INT NOT NULL,
                  note VARCHAR(32) DEFAULT 'a,b''c',
                  PRIMARY KEY (x),
                  UNIQUE (note),
                  CHECK (x > 0 AND "col_a" > 0),
                  FOREIGN KEY (x) REFERENCES other_tbl (x),
                  CONSTRAINT uq_mixed UNIQUE ("col_a", `col_b`, [col_c], x, note)
                )""";

        List<String> sqlServer = SqlBuilder.translateMigrationStatements(Database.SQLSERVER, mixed);
        assertThat(sqlServer).hasSize(2);
        assertThat(sqlServer.get(0)).doesNotContain("uq_mixed");
        assertThat(sqlServer.get(1))
                .isEqualTo("CREATE UNIQUE INDEX uq_mixed ON t_quoted (\"col_a\", `col_b`, [col_c], x, note) WHERE note IS NOT NULL");

        List<String> db2 = SqlBuilder.translateMigrationStatements(Database.DB2, mixed);
        assertThat(db2).hasSize(2);
        assertThat(db2.get(1))
                .isEqualTo("CREATE UNIQUE INDEX uq_mixed ON t_quoted (\"col_a\", `col_b`, [col_c], x, note) EXCLUDE NULL KEYS");

        // All-NOT-NULL unique constraint stays inline (single statement)
        String allNotNull = "CREATE TABLE t_nn (\"col_a\" INT NOT NULL, x INT NOT NULL, CONSTRAINT uq_nn UNIQUE (\"col_a\", x))";
        assertThat(SqlBuilder.translateMigrationStatements(Database.SQLSERVER, allNotNull)).hasSize(1);

        // Edge-case fragments: whitespace-less item, unbalanced ')' at depth 0, and unclosed quote prefixes in identifier list
        String edge = "CREATE TABLE t_edge (a INT NOT NULL, b INT, bare_token, stray), CONSTRAINT uq_edge UNIQUE (a, \"open_d, `open_b, [open_s, b))";
        List<String> edgeTranslated = SqlBuilder.translateMigrationStatements(Database.SQLSERVER, edge);
        assertThat(edgeTranslated).hasSize(2);
        assertThat(edgeTranslated.get(1))
                .isEqualTo("CREATE UNIQUE INDEX uq_edge ON t_edge (a, \"open_d, `open_b, [open_s, b) WHERE \"open_d IS NOT NULL AND `open_b IS NOT NULL AND [open_s IS NOT NULL AND b IS NOT NULL");
    }
}
