package io.github.jaeseongs95.opermand.store.sql;

import java.util.Objects;

/**
 * Portable SQL column data types mapped exhaustively to dialect-specific declarations for all seven supported DBMS products.
 */
public enum SqlDataType {

    LONG_TEXT {
        @Override
        public String forDatabase(SqlBuilder.Database database) {
            return switch (Objects.requireNonNull(database, "database")) {
                case POSTGRESQL -> "TEXT";
                case H2 -> "CHARACTER LARGE OBJECT(2147483647)";
                case ORACLE -> "CLOB";
                case DB2 -> "CLOB(2147483647)";
                case SQLSERVER -> "NVARCHAR(MAX)";
                case MARIADB, MYSQL -> "LONGTEXT";
            };
        }
    },

    TIMESTAMP {
        @Override
        public String forDatabase(SqlBuilder.Database database) {
            return switch (Objects.requireNonNull(database, "database")) {
                case SQLSERVER -> "DATETIME2(6)";
                case MARIADB, MYSQL -> "DATETIME(6)";
                case H2, POSTGRESQL, ORACLE, DB2 -> "TIMESTAMP";
            };
        }

        @Override
        public String forDatabase(SqlBuilder.Database database, String original) {
            Objects.requireNonNull(original, "original");
            return switch (Objects.requireNonNull(database, "database")) {
                case SQLSERVER -> "DATETIME2(6)";
                case MARIADB, MYSQL -> "DATETIME(6)";
                case H2, POSTGRESQL, ORACLE, DB2 -> original;
            };
        }
    },

    TIMESTAMP_6 {
        @Override
        public String forDatabase(SqlBuilder.Database database) {
            return switch (Objects.requireNonNull(database, "database")) {
                case SQLSERVER -> "DATETIME2(6)";
                case MARIADB, MYSQL -> "DATETIME(6)";
                case H2, POSTGRESQL, ORACLE, DB2 -> "TIMESTAMP(6)";
            };
        }

        @Override
        public String forDatabase(SqlBuilder.Database database, String original) {
            Objects.requireNonNull(original, "original");
            return switch (Objects.requireNonNull(database, "database")) {
                case SQLSERVER -> "DATETIME2(6)";
                case MARIADB, MYSQL -> "DATETIME(6)";
                case H2, POSTGRESQL, ORACLE, DB2 -> original;
            };
        }
    },

    OVERSIZED_VARCHAR {
        @Override
        public String forDatabase(SqlBuilder.Database database) {
            return switch (Objects.requireNonNull(database, "database")) {
                case ORACLE -> "CLOB";
                case H2, POSTGRESQL, DB2, SQLSERVER, MARIADB, MYSQL -> null;
            };
        }

        @Override
        public String forDatabase(SqlBuilder.Database database, String original) {
            Objects.requireNonNull(original, "original");
            return switch (Objects.requireNonNull(database, "database")) {
                case ORACLE -> "CLOB";
                case H2, POSTGRESQL, DB2, SQLSERVER, MARIADB, MYSQL -> original;
            };
        }
    };

    /** Returns the canonical SQL data type declaration for {@code database} (or {@code null} when only conditionally rewritten). */
    public abstract String forDatabase(SqlBuilder.Database database);

    /** Returns the dialect-specific SQL data type declaration, keeping {@code original} when unchanged on {@code database}. */
    public String forDatabase(SqlBuilder.Database database, String original) {
        Objects.requireNonNull(original, "original");
        return forDatabase(database);
    }
}
