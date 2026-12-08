package io.github.jaeseongs95.opermand.store.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.github.jaeseongs95.opermand.store.sql.SqlBuilder.Database;

/**
 * Behavioral and boundary tests for {@link SqlBuilder#translateMigrationDdl} covering lexical handling of quoted strings,
 * line and block comments, timestamp precision syntax, reserved column quoting, and leading-comment ALTER TABLE rewriting.
 */
class SqlBuilderDdlTranslationTest {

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

    @Test
    @DisplayName("Preserves single-quoted strings, double-quoted identifiers, escaped quotes, and comments untouched")
    void preservesLiteralsEscapedQuotesAndComments() {
        String sql = "CREATE TABLE _t1 (\n"
                + "  -- position scope timestamp(6) inside line comment\n"
                + "  /* block * comment with position and timestamp(6) */\n"
                + "  note VARCHAR(64) DEFAULT 'it''s a timestamp(6) position',\n"
                + "  \"quoted\"\"col\" VARCHAR(16),\n"
                + "  ratio INTEGER CHECK (10 / 2 - 1 > 0),\n"
                + "  position INTEGER,\n"
                + "  scope VARCHAR(32)\n"
                + ")";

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

    @Test
    @DisplayName("Rewrites ALTER TABLE ADD COLUMN past leading whitespace, line comments, and block comments")
    void rewritesAlterAddColumnPastLeadingTrivia() {
        String withTrivia = "  -- leading line comment\n"
                + "  /* leading * block comment */\n"
                + "  ALTER TABLE events ADD COLUMN occurred_at TIMESTAMP(6) NOT NULL  ";

        assertThat(SqlBuilder.translateMigrationDdl(Database.ORACLE, withTrivia))
                .isEqualTo("  -- leading line comment\n"
                        + "  /* leading * block comment */\n"
                        + "  ALTER TABLE events ADD (occurred_at TIMESTAMP(6) NOT NULL)");
        assertThat(SqlBuilder.translateMigrationDdl(Database.SQLSERVER, withTrivia))
                .isEqualTo("  -- leading line comment\n"
                        + "  /* leading * block comment */\n"
                        + "  ALTER TABLE events ADD occurred_at DATETIME2(6) NOT NULL");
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
}
