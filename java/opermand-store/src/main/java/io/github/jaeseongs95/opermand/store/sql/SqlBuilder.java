package io.github.jaeseongs95.opermand.store.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.boot.jdbc.DatabaseDriver;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.store.sql.DatabaseProductException.Reason;

/**
 * Builds SQL for the actual business database, resolving its product on first use. Ported from the SqlBuilder of AGS (Agent Governance Suite), as of commit 1ad1b8e7
 * (path {@code java/ags-api/src/main/java/io/github/jaeseongs95/ags/service/database/SqlBuilder.java};
 * same owner, AGPL-3.0-or-later), with the same structure, API, products and limit syntax: the only difference is the exception type, {@link DatabaseProductException}
 * in place of AGS {@code StoreException}; {@link #generateLongText} and {@link #generateEncodingProbe} are added in the shape of
 * {@code generateLimit} (a switch over every product without a default), with the text of the common SqlBuilder (the AGS original has neither method at that commit).
 * It opens no transaction: it joins the connection of the caller's transaction or borrows one for the single product read.
 */
@Component
public class SqlBuilder {
    /** The business database products the portal builds SQL for. */
    public enum Database { H2, POSTGRESQL, ORACLE, DB2, SQLSERVER, MARIADB, MYSQL }

    private final DataSource dataSource;
    private volatile Database resolved;

    public SqlBuilder(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private Database database() {
        Database result = resolved;
        if (result != null) {
            return result;
        }
        // Acquire before the lock: another thread may hold a transaction's only pool connection.
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            synchronized (this) {
                result = resolved;
                if (result == null) {
                    result = database(DatabaseDriver.fromProductName(connection.getMetaData().getDatabaseProductName()));
                    resolved = result;
                }
                return result;
            }
        } catch (SQLException failure) {
            throw new DatabaseProductException(Reason.STORE_UNREACHABLE, "Could not inspect business database product", failure);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    static Database database(DatabaseDriver driver) {
        return switch (driver) {
            case H2 -> Database.H2;
            case POSTGRESQL -> Database.POSTGRESQL;
            case ORACLE -> Database.ORACLE;
            case DB2 -> Database.DB2;
            case SQLSERVER -> Database.SQLSERVER;
            case MARIADB -> Database.MARIADB;
            case MYSQL -> Database.MYSQL;
            default -> throw new DatabaseProductException(Reason.UNSUPPORTED_DATABASE_PRODUCT, "Unsupported business database: " + driver);
        };
    }

    /** The parameter is a JDBC placeholder, not the value. */
    public String generateLimit(String parameter) {
        return generateLimit(database(), parameter);
    }

    static String generateLimit(Database database, String parameter) {
        // PostgreSQL: https://www.postgresql.org/docs/current/sql-select.html
        // H2: https://h2database.com/html/commands.html#select
        // Oracle: https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/SELECT.html
        // Db2: https://www.ibm.com/docs/en/db2/12.1.x?topic=design-guidelines-restricting-select-statements
        // SQL Server: https://learn.microsoft.com/en-us/sql/t-sql/queries/select-order-by-clause-transact-sql
        // MariaDB 10.6+: https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/select-offset-fetch
        // MySQL: https://dev.mysql.com/doc/refman/8.4/en/select.html
        return switch (database) {
            case H2, POSTGRESQL, ORACLE, DB2 -> "FETCH FIRST " + parameter + " ROWS ONLY";
            case SQLSERVER, MARIADB -> "OFFSET 0 ROWS FETCH NEXT " + parameter + " ROWS ONLY";
            case MYSQL -> "LIMIT " + parameter;
        };
    }

    /**
     * The declaration of a column that holds a text of no fixed size (the migration scripts' {@code ${LONG_TEXT}}), spelled as the product takes it. It is a fixed table, not a
     * reading of the driver: a driver's {@code getTypeInfo()} CREATE_PARAMS is free text (MariaDB's driver reports the character set and collation options of LONGTEXT, not a length).
     * Where an omitted length would make the limit small, the length is written.
     */
    public static String generateLongText(Database database) {
        // PostgreSQL text, any length up to about 1 GB: https://www.postgresql.org/docs/current/datatype-character.html
        // H2 CHARACTER LARGE OBJECT: the datatypes page does not state the limit of an omitted length (https://h2database.com/html/datatypes.html#character_large_object_type),
        //     so the largest length is written (2147483647 is accepted by H2 2.4.240: measured by the SSH MCP, 400,000 Korean characters round trip).
        // Oracle CLOB takes no length, (4 GB - 1) * block size: https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/Data-Types.html
        // Db2 CLOB is up to 2,147,483,647 bytes, and 1,048,576 (1M) code units when the length is omitted:
        //     https://www.ibm.com/docs/en/db2/12.1.x?topic=list-character-strings and https://www.ibm.com/docs/en/db2/12.1.x?topic=statements-create-table
        // SQL Server NVARCHAR(MAX), up to 2^31-1 bytes, UTF-16 whatever the collation (VARCHAR(MAX) holds Korean only with a UTF-8 collation of 2019 or later):
        //     https://learn.microsoft.com/en-us/sql/t-sql/data-types/nchar-and-nvarchar-transact-sql
        // MariaDB LONGTEXT, 4,294,967,295 bytes, takes no length: https://mariadb.com/docs/server/reference/data-types/string-data-types/longtext
        // MySQL LONGTEXT, 4,294,967,295 bytes, takes no length: https://dev.mysql.com/doc/refman/8.4/en/string-type-syntax.html
        return switch (database) {
            case POSTGRESQL -> "TEXT";
            case H2 -> "CHARACTER LARGE OBJECT(2147483647)";
            case ORACLE -> "CLOB";
            case DB2 -> "CLOB(2147483647)";
            case SQLSERVER -> "NVARCHAR(MAX)";
            case MARIADB, MYSQL -> "LONGTEXT";
        };
    }

    /**
     * A query with two {@code ?} (the same text twice) for the start-up check that the database takes UTF-8 text in the character type the schema uses (the migration scripts'
     * {@code VARCHAR}; {@code VARCHAR2} on Oracle). The text is cast to that type, and the query returns two columns: the number of characters the database counts in the cast
     * value, and the cast value itself. The count catches a database that counts bytes (PostgreSQL's SQL_ASCII); the value catches a type that loses the text (a {@code VARCHAR}
     * of a code page that has no Korean turns it into {@code ??}, and then the count is still 2). Both must equal the text.
     *
     * <p>It is a fixed table by dialect, not a JDBC scalar function escape ({@code {fn CHAR_LENGTH(...)}}): the escape's translation is each driver's own and a driver's
     * documentation of it could not be confirmed for all seven products, and the products differ in more than the function name (a FROM clause, the type name). Where a cast
     * to {@code CHAR(n)} would pad the value (PostgreSQL's value comes back padded), a variable-length type is used.
     */
    public static String generateEncodingProbe(Database database) {
        // PostgreSQL char_length: https://www.postgresql.org/docs/current/functions-string.html
        // H2 CHAR_LENGTH: https://h2database.com/html/functions.html#char_length
        // MySQL CHAR_LENGTH (code points; CAST has CHAR, not VARCHAR, and CAST ... AS CHAR(n) is not padded): https://dev.mysql.com/doc/refman/8.4/en/string-functions.html
        // MariaDB CHAR_LENGTH: https://mariadb.com/docs/server/reference/sql-functions/string-functions/char_length
        // Oracle LENGTH (characters), VARCHAR2, FROM DUAL as before 23ai: https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/LENGTH.html
        // Db2 CHARACTER_LENGTH(... USING CODEUNITS32), FROM SYSIBM.SYSDUMMY1: https://www.ibm.com/docs/en/db2/12.1.x?topic=functions-character-length
        // SQL Server has no CHAR_LENGTH: LEN counts characters (and drops trailing spaces): https://learn.microsoft.com/en-us/sql/t-sql/functions/len-transact-sql
        //     The cast is to VARCHAR, not NVARCHAR: NVARCHAR is UTF-16 whatever the collation and would always pass, while the schema's VARCHAR holds Korean only with a UTF-8 collation
        //     (SQL Server 2019 or later), https://learn.microsoft.com/en-us/sql/t-sql/data-types/char-and-varchar-transact-sql
        return switch (database) {
            case POSTGRESQL, H2 -> "SELECT CHAR_LENGTH(CAST(? AS VARCHAR(10))), CAST(? AS VARCHAR(10))";
            case MARIADB, MYSQL -> "SELECT CHAR_LENGTH(CAST(? AS CHAR(10))), CAST(? AS CHAR(10))";
            case ORACLE -> "SELECT LENGTH(CAST(? AS VARCHAR2(10))), CAST(? AS VARCHAR2(10)) FROM DUAL";
            case DB2 -> "SELECT CHARACTER_LENGTH(CAST(? AS VARCHAR(10)) USING CODEUNITS32), CAST(? AS VARCHAR(10)) FROM SYSIBM.SYSDUMMY1";
            case SQLSERVER -> "SELECT LEN(CAST(? AS VARCHAR(10))), CAST(? AS VARCHAR(10))";
        };
    }

    /**
     * Catalog query returning 1+ when a schema/owner (lower-cased parameter {@code ?}) exists (SSH_PORTAL-D-0109).
     * Oracle has no {@code information_schema} (uses {@code all_users}); Db2 uses {@code syscat.schemata}.
     */
    public static String generateSchemaExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM all_users WHERE LOWER(username) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.schemata WHERE LOWER(schemaname) = ?";
            case H2, POSTGRESQL, MARIADB, MYSQL, SQLSERVER -> "SELECT COUNT(*) FROM information_schema.schemata WHERE LOWER(schema_name) = ?";
        };
    }

    /**
     * Catalog query returning 1+ when a table (lower-cased schema {@code ?}, lower-cased table name {@code ?}) exists (SSH_PORTAL-D-0109).
     * Oracle has no {@code information_schema} (uses {@code all_tables}); Db2 uses {@code syscat.tables}.
     */
    public static String generateTableExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM all_tables WHERE LOWER(owner) = ? AND LOWER(table_name) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.tables WHERE LOWER(tabschema) = ? AND LOWER(tabname) = ?";
            case H2, POSTGRESQL, MARIADB, MYSQL, SQLSERVER -> "SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_schema) = ? AND LOWER(table_name) = ?";
        };
    }

    /**
     * Catalog query returning 1+ when a table (lower-cased table name {@code ?}) exists in the current default schema (SSH_PORTAL-D-0141).
     */
    public static String generateCurrentSchemaTableExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM user_tables WHERE LOWER(table_name) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.tables WHERE tabschema = CURRENT SCHEMA AND LOWER(tabname) = ?";
            case H2 -> "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = CURRENT_SCHEMA AND LOWER(table_name) = ?";
            case POSTGRESQL -> "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = CURRENT_SCHEMA() AND LOWER(table_name) = ?";
            case MARIADB, MYSQL -> "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND LOWER(table_name) = ?";
            case SQLSERVER -> "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = SCHEMA_NAME() AND LOWER(table_name) = ?";
        };
    }

    /**
     * Timestamp column declaration for migration history tables (SSH_PORTAL-D-0109).
     * MariaDB and MySQL default the first {@code TIMESTAMP NOT NULL} column to {@code ON UPDATE CURRENT_TIMESTAMP} when {@code explicit_defaults_for_timestamp=OFF},
     * silently corrupting {@code applied_at} when {@code outcome} is updated; {@code DATETIME(6)} stores exact UTC without auto-update or 2038 truncation.
     */
    public static String generateHistoryTimestampType(Database database) {
        return switch (database) {
            case MARIADB, MYSQL -> "DATETIME(6)";
            case H2, POSTGRESQL, ORACLE, DB2, SQLSERVER -> "TIMESTAMP";
        };
    }

    private static final Pattern ALTER_ADD_COLUMN = Pattern.compile(
            "^(\\s*ALTER\\s+TABLE\\s+[A-Za-z0-9_.\"`\\[\\]]+)\\s+ADD\\s+COLUMN\\s+(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Whether DDL statements participate in transaction rollback (SSH_PORTAL-D-0141).
     * H2, MariaDB, MySQL, and Oracle implicitly commit on DDL, so mid-script failures require compensating cleanup or resume of already-created objects.
     */
    public static boolean supportsTransactionalDdl(Database database) {
        return switch (database) {
            case POSTGRESQL, DB2, SQLSERVER -> true;
            case H2, ORACLE, MARIADB, MYSQL -> false;
        };
    }

    /** Translates a single portable migration DDL/DML statement for this builder's database product without altering script checksums. */
    public String translateMigrationDdl(String statement) {
        return translateMigrationDdl(database(), statement);
    }

    /**
     * Translates a portable {@code db/expand} SQL statement for the target {@link Database} dialect at execution time:
     * rewrites {@code ALTER TABLE ... ADD COLUMN} (Oracle {@code ADD (...)}, SQL Server {@code ADD ...}), converts
     * {@code TIMESTAMP(6)} / {@code TIMESTAMP} for SQL Server ({@code DATETIME2(6)}) and MariaDB/MySQL ({@code DATETIME(6)}),
     * and quotes reserved column names ({@code position}, {@code scope}) outside string literals and comments.
     */
    public static String translateMigrationDdl(Database database, String statement) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(statement, "statement");
        String tokensTranslated = translateDdlTokens(database, statement);
        return rewriteAlterAddColumn(database, tokensTranslated);
    }

    private static String translateDdlTokens(Database database, String sql) {
        StringBuilder out = new StringBuilder(sql.length() + 16);
        int i = 0;
        int len = sql.length();
        while (i < len) {
            char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"') {
                i = copyQuoted(sql, i, ch, out);
            } else if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i = copyLineComment(sql, i, out);
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i = copyBlockComment(sql, i, out);
            } else if (isIdentifierStart(ch)) {
                i = translateIdentifierToken(database, sql, i, out);
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static int copyQuoted(String sql, int start, char quote, StringBuilder out) {
        int i = start + 1;
        int len = sql.length();
        out.append(quote);
        while (i < len) {
            char c = sql.charAt(i);
            out.append(c);
            i++;
            if (c == quote) {
                if (i < len && sql.charAt(i) == quote) {
                    out.append(quote);
                    i++;
                } else {
                    break;
                }
            }
        }
        return i;
    }

    private static int copyLineComment(String sql, int start, StringBuilder out) {
        int i = start;
        int len = sql.length();
        while (i < len && sql.charAt(i) != '\n') {
            out.append(sql.charAt(i++));
        }
        return i;
    }

    private static int copyBlockComment(String sql, int start, StringBuilder out) {
        int i = start + 2;
        int len = sql.length();
        out.append("/*");
        while (i < len) {
            char c = sql.charAt(i++);
            out.append(c);
            if (c == '*' && i < len && sql.charAt(i) == '/') {
                out.append('/');
                i++;
                break;
            }
        }
        return i;
    }

    private static int translateIdentifierToken(Database database, String sql, int start, StringBuilder out) {
        int len = sql.length();
        int end = start + 1;
        while (end < len && isIdentifierPart(sql.charAt(end))) {
            end++;
        }
        String word = sql.substring(start, end);
        String lower = word.toLowerCase(Locale.ROOT);
        if ("timestamp".equals(lower)) {
            int precisionEnd = matchTimestampPrecisionSix(sql, end);
            if (precisionEnd > 0) {
                out.append(translateTimestampType(database, sql.substring(start, precisionEnd)));
                return precisionEnd;
            }
            if (!nextNonSpaceIsParen(sql, end)) {
                out.append(translateTimestampType(database, word));
                return end;
            }
        } else if ("position".equals(lower) || "scope".equals(lower)) {
            out.append(quoteReservedColumn(database, lower));
            return end;
        }
        out.append(word);
        return end;
    }

    private static int matchTimestampPrecisionSix(String sql, int pos) {
        int len = sql.length();
        int i = pos;
        while (i < len && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        if (i + 2 < len && sql.charAt(i) == '(' && sql.charAt(i + 1) == '6' && sql.charAt(i + 2) == ')') {
            return i + 3;
        }
        return -1;
    }

    private static boolean nextNonSpaceIsParen(String sql, int pos) {
        int i = pos;
        int len = sql.length();
        while (i < len && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i < len && sql.charAt(i) == '(';
    }

    private static String translateTimestampType(Database database, String original) {
        return switch (database) {
            case SQLSERVER -> "DATETIME2(6)";
            case MARIADB, MYSQL -> "DATETIME(6)";
            case H2, POSTGRESQL, ORACLE, DB2 -> original;
        };
    }

    private static String quoteReservedColumn(Database database, String lowerColumn) {
        return switch (database) {
            case POSTGRESQL -> "\"" + lowerColumn + "\"";
            case H2, ORACLE, DB2 -> "\"" + lowerColumn.toUpperCase(Locale.ROOT) + "\"";
            case MARIADB, MYSQL -> "`" + lowerColumn + "`";
            case SQLSERVER -> "[" + lowerColumn + "]";
        };
    }

    private static String rewriteAlterAddColumn(Database database, String statement) {
        int sqlStart = skipLeadingWhitespaceAndComments(statement);
        String tail = statement.substring(sqlStart);
        Matcher matcher = ALTER_ADD_COLUMN.matcher(tail);
        if (!matcher.matches()) {
            return statement;
        }
        String leading = statement.substring(0, sqlStart);
        String prefix = matcher.group(1);
        String colDef = matcher.group(2).trim();
        return switch (database) {
            case ORACLE -> leading + prefix + " ADD (" + colDef + ")";
            case SQLSERVER -> leading + prefix + " ADD " + colDef;
            case H2, POSTGRESQL, DB2, MARIADB, MYSQL -> statement;
        };
    }

    private static int skipLeadingWhitespaceAndComments(String sql) {
        int i = 0;
        int len = sql.length();
        while (i < len) {
            char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
            } else if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(len, i + 2);
            } else {
                break;
            }
        }
        return i;
    }

    private static boolean isIdentifierStart(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
    }

    private static boolean isIdentifierPart(char ch) {
        return isIdentifierStart(ch) || (ch >= '0' && ch <= '9');
    }

    /** Appends the dialect's row limit to an otherwise complete query. */
    public String applyLimit(String statement, String parameter) {
        return statement + " " + generateLimit(parameter);
    }

    /** Starts a short-lived statement from fixed SQL. */
    public Statement query(String sql) {
        return new Statement(sql);
    }

    public final class Statement {
        private final StringBuilder sql;

        private Statement(String base) {
            sql = new StringBuilder(base);
        }

        /** The fixed pattern may use %1$d for the zero-based parameter suffix. */
        public Statement orGroup(String pattern, int count) {
            sql.append('(');
            if (count == 0) {
                sql.append("1 = 0");
            }
            for (int index = 0; index < count; index++) {
                if (index > 0) {
                    sql.append(" OR ");
                }
                // Locale.ROOT: the suffix is a number in a statement, and the default format locale may write it with other digits (D-0165).
                sql.append(String.format(Locale.ROOT, pattern, index));
            }
            sql.append(')');
            return this;
        }

        public Statement and(String condition) {
            sql.append(" AND ").append(condition);
            return this;
        }

        public Statement orderBy(String columns) {
            sql.append(" ORDER BY ").append(columns);
            return this;
        }

        public Statement append(String fixedSql) {
            sql.append(fixedSql);
            return this;
        }

        public String build() {
            database();
            return sql.toString();
        }

        public String limit(String parameter) {
            return applyLimit(build(), parameter);
        }
    }

    /** Refuses a product different from the actual DataSource product. */
    public void requireSame(String productName) {
        requireSame(database(), database(DatabaseDriver.fromProductName(productName)));
    }

    /** The product a JDBC URL names (no connection is made); Reason.UNSUPPORTED_DATABASE_PRODUCT for one the portal has no SQL for. */
    public static Database ofJdbcUrl(String jdbcUrl) {
        return database(DatabaseDriver.fromJdbcUrl(jdbcUrl));
    }

    /** The product a connection reports ({@code DatabaseMetaData.getDatabaseProductName()}); Reason.UNSUPPORTED_DATABASE_PRODUCT for one the portal has no SQL for. */
    public static Database ofProductName(String productName) {
        return database(DatabaseDriver.fromProductName(productName));
    }

    /** Checks the configured URL against the pool product before the pool is made ready. */
    public static void requireSame(String jdbcUrl, String productName) {
        requireSame(ofJdbcUrl(jdbcUrl), database(DatabaseDriver.fromProductName(productName)));
    }

    private static void requireSame(Database configured, Database actual) {
        if (configured != actual) {
            throw new DatabaseProductException(Reason.DATABASE_PRODUCT_MISMATCH,
                    "Configured business database " + configured + " does not match connected product " + actual);
        }
    }
}
