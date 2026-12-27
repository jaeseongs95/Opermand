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

import io.github.jaeseongs95.opermand.store.sql.DatabaseProductException.Reason;

/**
 * Builds dialect-specific SQL fragments for the configured business database, resolving its product on first use.
 * Supports H2, PostgreSQL, Oracle, Db2, SQL Server, MariaDB, and MySQL through exhaustive product switches in
 * {@link #generateLimit}, {@link #generateLongText}, and {@link #generateEncodingProbe}, throwing
 * {@link DatabaseProductException} when a database product is unrecognized or unsupported.
 * It opens no transaction: it joins the connection of the caller's transaction or borrows one for the single product read.
 */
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
        return SqlDataType.LONG_TEXT.forDatabase(database);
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
     * Catalog query returning 1+ when a schema/owner (lower-cased parameter {@code ?}) exists.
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
     * Catalog query returning 1+ when a table (lower-cased schema {@code ?}, lower-cased table name {@code ?}) exists.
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
     * Catalog query returning 1+ when a table (lower-cased table name {@code ?}) exists in the current default schema.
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
     * Catalog query returning 1+ when an index (lower-cased table {@code ?}, lower-cased index name {@code ?}) exists in the current default schema.
     */
    public static String generateIndexExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM user_indexes WHERE LOWER(table_name) = ? AND LOWER(index_name) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.indexes WHERE tabschema = CURRENT SCHEMA AND LOWER(tabname) = ? AND LOWER(indname) = ?";
            case H2 -> "SELECT COUNT(*) FROM information_schema.indexes WHERE table_schema = CURRENT_SCHEMA AND LOWER(table_name) = ? AND LOWER(index_name) = ?";
            case POSTGRESQL -> "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = CURRENT_SCHEMA() AND LOWER(tablename) = ? AND LOWER(indexname) = ?";
            case MARIADB, MYSQL -> "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND LOWER(table_name) = ? AND LOWER(index_name) = ?";
            case SQLSERVER -> "SELECT COUNT(*) FROM sys.indexes i JOIN sys.tables t ON t.object_id = i.object_id WHERE t.schema_id = SCHEMA_ID() AND LOWER(t.name) = ? AND LOWER(i.name) = ?";
        };
    }

    /**
     * Catalog query returning 1+ when a column (lower-cased table {@code ?}, lower-cased column name {@code ?}) exists in the current default schema.
     */
    public static String generateColumnExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM user_tab_columns WHERE LOWER(table_name) = ? AND LOWER(column_name) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.columns WHERE tabschema = CURRENT SCHEMA AND LOWER(tabname) = ? AND LOWER(colname) = ?";
            case H2 -> "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = CURRENT_SCHEMA AND LOWER(table_name) = ? AND LOWER(column_name) = ?";
            case POSTGRESQL -> "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = CURRENT_SCHEMA() AND LOWER(table_name) = ? AND LOWER(column_name) = ?";
            case MARIADB, MYSQL -> "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND LOWER(table_name) = ? AND LOWER(column_name) = ?";
            case SQLSERVER -> "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = SCHEMA_NAME() AND LOWER(table_name) = ? AND LOWER(column_name) = ?";
        };
    }

    /**
     * Catalog query returning 1+ when a table constraint (lower-cased table {@code ?}, lower-cased constraint name {@code ?}) exists in the current default schema.
     */
    public static String generateConstraintExistsQuery(Database database) {
        return switch (database) {
            case ORACLE -> "SELECT COUNT(*) FROM user_constraints WHERE LOWER(table_name) = ? AND LOWER(constraint_name) = ?";
            case DB2 -> "SELECT COUNT(*) FROM syscat.tabconst WHERE tabschema = CURRENT SCHEMA AND LOWER(tabname) = ? AND LOWER(constname) = ?";
            case H2 -> "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = CURRENT_SCHEMA AND LOWER(table_name) = ? AND LOWER(constraint_name) = ?";
            case POSTGRESQL -> "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = CURRENT_SCHEMA() AND LOWER(table_name) = ? AND LOWER(constraint_name) = ?";
            case MARIADB, MYSQL -> "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = DATABASE() AND LOWER(table_name) = ? AND LOWER(constraint_name) = ?";
            case SQLSERVER -> "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = SCHEMA_NAME() AND LOWER(table_name) = ? AND LOWER(constraint_name) = ?";
        };
    }

    /**
     * Timestamp column declaration for migration history tables.
     * MariaDB and MySQL default the first {@code TIMESTAMP NOT NULL} column to {@code ON UPDATE CURRENT_TIMESTAMP} when {@code explicit_defaults_for_timestamp=OFF},
     * silently corrupting {@code applied_at} when {@code outcome} is updated; {@code DATETIME(6)} stores exact UTC without auto-update or 2038 truncation.
     * SQL Server {@code TIMESTAMP} is an opaque auto-generated binary rowversion rather than a date/time type, so {@code DATETIME2(6)} is required.
     */
    public static String generateHistoryTimestampType(Database database) {
        return SqlDataType.TIMESTAMP.forDatabase(database);
    }

    /** Validates a single or schema-qualified SQL identifier (unquoted or balanced double-quoted with {@code ""} escapes). */
    public static String requireSafeSqlIdentifier(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            throw new IllegalArgumentException("SQL identifier must not be empty");
        }
        int i = 0;
        int len = identifier.length();
        while (i < len) {
            if (identifier.charAt(i) == '"') {
                i++;
                int contentStart = i;
                boolean closed = false;
                while (i < len) {
                    char ch = identifier.charAt(i);
                    if (ch < 0x20 || ch == 0x7F) {
                        throw new IllegalArgumentException("Unsafe control character in SQL identifier");
                    }
                    if (ch == '"') {
                        if (i + 1 < len && identifier.charAt(i + 1) == '"') {
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    i++;
                }
                if (!closed || i - 1 == contentStart) {
                    throw new IllegalArgumentException("Malformed quoted SQL identifier: " + identifier);
                }
            } else {
                int start = i;
                while (i < len && identifier.charAt(i) != '.') {
                    char ch = identifier.charAt(i);
                    boolean validStart = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
                    boolean validPart = validStart || (ch >= '0' && ch <= '9');
                    if (i == start ? !validStart : !validPart) {
                        throw new IllegalArgumentException("Unsafe SQL identifier: " + identifier);
                    }
                    i++;
                }
                if (i == start) {
                    throw new IllegalArgumentException("Empty segment in SQL identifier: " + identifier);
                }
            }
            if (i < len) {
                if (identifier.charAt(i) != '.' || i + 1 == len) {
                    throw new IllegalArgumentException("Malformed qualified SQL identifier: " + identifier);
                }
                i++;
            }
        }
        return identifier;
    }

    /** DDL statement to drop an index created during non-transactional migration compensation. */
    public static String generateDropIndexStatement(Database database, String tableName, String indexName) {
        String safeIndex = requireSafeSqlIdentifier(indexName);
        return switch (database) {
            case MARIADB, MYSQL -> "DROP INDEX " + safeIndex + " ON " + requireSafeSqlIdentifier(tableName);
            case H2, POSTGRESQL, ORACLE, DB2, SQLSERVER -> "DROP INDEX " + safeIndex;
        };
    }

    private static final Pattern ALTER_ADD_COLUMN = Pattern.compile(
            "^(ALTER\\s++TABLE\\s++[A-Za-z0-9_.\"`\\[\\]]++)\\s++ADD\\s++COLUMN\\s++(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CREATE_TABLE_BLOCK = Pattern.compile(
            "^(CREATE\\s++TABLE\\s++(?:IF\\s++NOT\\s++EXISTS\\s++)?([A-Za-z0-9_.\"]++))\\s*\\((.*)\\)\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern UNIQUE_CONSTRAINT_CLAUSE = Pattern.compile(
            "^CONSTRAINT\\s++([A-Za-z0-9_.\"]++)\\s++UNIQUE\\s*\\(([^)]+)\\)\\s*$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Whether DDL statements participate in transaction rollback.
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
     * adapts {@code CHAR_LENGTH}, and converts oversized {@code VARCHAR(>4000)} to {@code CLOB} on Oracle,
     * and quotes reserved column names ({@code position}, {@code scope}) outside string literals and comments.
     */
    public static String translateMigrationDdl(Database database, String statement) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(statement, "statement");
        String tokensTranslated = translateDdlTokens(database, statement);
        return rewriteAlterAddColumn(database, tokensTranslated);
    }

    /**
     * Translates one portable {@code db/expand} SQL statement into one or more statements executable on {@code database}.
     * On SQL Server and Db2, nullable {@code CONSTRAINT ... UNIQUE (...)} table clauses are converted into filtered or
     * null-excluding unique indexes so multiple {@code NULL} rows remain valid across all supported databases.
     */
    public static java.util.List<String> translateMigrationStatements(Database database, String statement) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(statement, "statement");
        if (database != Database.SQLSERVER && database != Database.DB2) {
            return java.util.List.of(translateMigrationDdl(database, statement));
        }
        int sqlStart = skipLeadingWhitespaceAndComments(statement);
        String leading = statement.substring(0, sqlStart);
        String tail = statement.substring(sqlStart);
        Matcher tableMatcher = CREATE_TABLE_BLOCK.matcher(tail);
        if (!tableMatcher.matches()) {
            return java.util.List.of(translateMigrationDdl(database, statement));
        }
        String createPrefix = tableMatcher.group(1);
        String tableName = tableMatcher.group(2);
        String body = tableMatcher.group(3);
        java.util.List<String> items = splitTopLevelComma(body);
        java.util.Set<String> notNullCols = new java.util.HashSet<>();
        for (String item : items) {
            String trimmed = item.trim();
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (!upper.startsWith("CONSTRAINT ") && !upper.startsWith("PRIMARY KEY") && !upper.startsWith("UNIQUE")
                    && !upper.startsWith("CHECK") && !upper.startsWith("FOREIGN KEY")) {
                int space = findFirstWhitespace(trimmed);
                if (space > 0 && containsNotNullOutsideLiterals(trimmed)) {
                    notNullCols.add(unquoteIdentifier(trimmed.substring(0, space)).toLowerCase(Locale.ROOT));
                }
            }
        }
        java.util.List<String> keptItems = new java.util.ArrayList<>(items.size());
        java.util.List<String> extraIndexes = new java.util.ArrayList<>();
        for (String item : items) {
            Matcher uq = UNIQUE_CONSTRAINT_CLAUSE.matcher(item.trim());
            if (uq.matches()) {
                String constraintName = uq.group(1);
                String colsRaw = uq.group(2);
                java.util.List<String> nullableCols = new java.util.ArrayList<>();
                for (String rawCol : colsRaw.split(",")) {
                    String col = unquoteIdentifier(rawCol.trim()).toLowerCase(Locale.ROOT);
                    if (!notNullCols.contains(col)) {
                        nullableCols.add(col);
                    }
                }
                if (!nullableCols.isEmpty()) {
                    if (database == Database.SQLSERVER) {
                        StringBuilder predicate = new StringBuilder();
                        for (int idx = 0; idx < nullableCols.size(); idx++) {
                            if (idx > 0) {
                                predicate.append(" AND ");
                            }
                            predicate.append(nullableCols.get(idx)).append(" IS NOT NULL");
                        }
                        extraIndexes.add("CREATE UNIQUE INDEX " + constraintName + " ON " + tableName
                                + " (" + colsRaw.trim() + ") WHERE " + predicate);
                    } else {
                        extraIndexes.add("CREATE UNIQUE INDEX " + constraintName + " ON " + tableName
                                + " (" + colsRaw.trim() + ") EXCLUDE NULL KEYS");
                    }
                    continue;
                }
            }
            keptItems.add(item);
        }
        if (extraIndexes.isEmpty()) {
            return java.util.List.of(translateMigrationDdl(database, statement));
        }
        java.util.List<String> result = new java.util.ArrayList<>(1 + extraIndexes.size());
        String rebuiltCreate = leading + createPrefix + " (" + String.join(",", keptItems) + ")";
        result.add(translateMigrationDdl(database, rebuiltCreate));
        for (String indexSql : extraIndexes) {
            result.add(translateMigrationDdl(database, indexSql));
        }
        return java.util.List.copyOf(result);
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
        switch (lower) {
            case "timestamp" -> {
                int precisionEnd = matchTimestampPrecisionSix(sql, end);
                if (precisionEnd > 0) {
                    out.append(SqlDataType.TIMESTAMP_6.forDatabase(database, sql.substring(start, precisionEnd)));
                    return precisionEnd;
                }
                if (!nextNonSpaceIsParen(sql, end)) {
                    out.append(SqlDataType.TIMESTAMP.forDatabase(database, word));
                    return end;
                }
            }
            case "char_length" -> {
                int openParen = nextNonSpaceParenIndex(sql, end);
                if (openParen >= 0) {
                    if (database == Database.ORACLE) {
                        out.append("LENGTH");
                        return end;
                    }
                    if (database == Database.SQLSERVER) {
                        out.append("LEN");
                        return end;
                    }
                    if (database == Database.DB2) {
                        int closeParen = findMatchingParen(sql, openParen);
                        if (closeParen > openParen) {
                            String inner = translateDdlTokens(database, sql.substring(openParen + 1, closeParen));
                            out.append("CHARACTER_LENGTH(").append(inner).append(" USING CODEUNITS32)");
                            return closeParen + 1;
                        }
                    }
                }
            }
            case "varchar" -> {
                int openParen = nextNonSpaceParenIndex(sql, end);
                if (openParen >= 0) {
                    int closeParen = findMatchingParen(sql, openParen);
                    if (closeParen > openParen) {
                        String lenRaw = sql.substring(openParen + 1, closeParen).trim();
                        if (exceedsVarcharThreshold(lenRaw)) {
                            out.append(SqlDataType.OVERSIZED_VARCHAR.forDatabase(database, sql.substring(start, closeParen + 1)));
                            return closeParen + 1;
                        }
                    }
                }
            }
            default -> {
                SqlReservedColumn reserved = SqlReservedColumn.match(lower);
                if (reserved != null) {
                    out.append(reserved.quote(database));
                    return end;
                }
            }
        }
        out.append(word);
        return end;
    }

    private static boolean exceedsVarcharThreshold(String lenRaw) {
        if (lenRaw.isEmpty()) {
            return false;
        }
        long value = 0L;
        for (int i = 0; i < lenRaw.length(); i++) {
            char c = lenRaw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            value = value * 10L + (c - '0');
            if (value > Integer.MAX_VALUE) {
                return false;
            }
        }
        return value > 4000L;
    }

    private static int nextNonSpaceParenIndex(String sql, int pos) {
        int i = pos;
        int len = sql.length();
        while (i < len && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return (i < len && sql.charAt(i) == '(') ? i : -1;
    }

    private static int findMatchingParen(String sql, int openParenIndex) {
        int depth = 0;
        int len = sql.length();
        for (int i = openParenIndex; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipQuoted(sql, i, c) - 1;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int skipQuoted(String sql, int start, char quote) {
        int i = start + 1;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i++);
            if (c == quote) {
                if (i < len && sql.charAt(i) == quote) {
                    i++;
                } else {
                    break;
                }
            }
        }
        return i;
    }

    private static java.util.List<String> splitTopLevelComma(String body) {
        java.util.List<String> items = new java.util.ArrayList<>();
        int depth = 0;
        int start = 0;
        int len = body.length();
        for (int i = 0; i < len; i++) {
            char c = body.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipQuoted(body, i, c) - 1;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                items.add(body.substring(start, i));
                start = i + 1;
            }
        }
        items.add(body.substring(start));
        return items;
    }

    private static int findFirstWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static final Pattern NOT_NULL_PATTERN = Pattern.compile("\\bNOT\\s+NULL\\b");

    private static boolean containsNotNullOutsideLiterals(String sql) {
        StringBuilder codeOnly = new StringBuilder(sql.length());
        int len = sql.length();
        for (int i = 0; i < len; ) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipQuoted(sql, i, c);
                codeOnly.append(' ');
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? len : nl + 1;
                codeOnly.append(' ');
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? len : close + 2;
                codeOnly.append(' ');
            } else {
                codeOnly.append(Character.toUpperCase(c));
                i++;
            }
        }
        return NOT_NULL_PATTERN.matcher(codeOnly).find();
    }

    private static String unquoteIdentifier(String id) {
        if (id.length() >= 2 && ((id.startsWith("\"") && id.endsWith("\""))
                || (id.startsWith("`") && id.endsWith("`"))
                || (id.startsWith("[") && id.endsWith("]")))) {
            String inner = id.substring(1, id.length() - 1);
            return id.startsWith("\"") ? inner.replace("\"\"", "\"") : inner;
        }
        return id;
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
                // Locale.ROOT: the suffix is a number in a statement, and the default format locale may write it with other digits.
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
