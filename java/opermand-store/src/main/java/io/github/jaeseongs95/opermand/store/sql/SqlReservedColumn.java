package io.github.jaeseongs95.opermand.store.sql;

import java.util.Locale;

/**
 * Schema column names that are SQL reserved keywords across supported dialects and must be quoted during DDL translation.
 */
enum SqlReservedColumn {

    POSITION("position"),
    SCOPE("scope");

    private final String lowerName;

    SqlReservedColumn(String lowerName) {
        this.lowerName = lowerName;
    }

    static SqlReservedColumn match(String identifier) {
        if (identifier == null) {
            return null;
        }
        return switch (identifier.toLowerCase(Locale.ROOT)) {
            case "position" -> POSITION;
            case "scope" -> SCOPE;
            default -> null;
        };
    }

    String quote(SqlBuilder.Database database) {
        return switch (database) {
            case POSTGRESQL -> "\"" + lowerName + "\"";
            case H2, ORACLE, DB2 -> "\"" + lowerName.toUpperCase(Locale.ROOT) + "\"";
            case MARIADB, MYSQL -> "`" + lowerName + "`";
            case SQLSERVER -> "[" + lowerName + "]";
        };
    }
}
