package io.github.jaeseongs95.opermand.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.util.Objects;

import org.slf4j.Logger;

/**
 * Shared JDBC savepoint lifecycle, SQLState extraction, and log-field sanitization collaborator used by store adapters.
 */
public final class JdbcSavepoints {

    public static final String UNIQUE_VIOLATION_SQL_STATE = "23505";
    private static final int MAX_CAUSE_DEPTH = 16;

    private final Logger log;

    public JdbcSavepoints(Logger log) {
        this.log = Objects.requireNonNull(log, "log");
    }

    /** Returns the first non-null {@link SQLException#getSQLState()} within the bounded cause chain, or {@code "unknown"}. */
    public String extractSqlState(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            current = current.getCause();
        }
        return "unknown";
    }

    /** Returns {@code true} when any {@link SQLException} in the bounded cause chain has SQLState {@code 23505}. */
    public boolean hasUniqueViolationSqlState(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sqlEx && UNIQUE_VIOLATION_SQL_STATE.equals(sqlEx.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Releases {@code savepoint} when non-null, tolerating drivers that throw {@link SQLFeatureNotSupportedException}. */
    public void releaseIfPresent(Connection conn, Savepoint savepoint) throws SQLException {
        if (savepoint == null) {
            return;
        }
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLFeatureNotSupportedException ex) {
            log.debug("Savepoint release is unsupported by JDBC driver; commit cleans up", ex);
        }
    }

    /** Rolls back and releases {@code savepoint} when non-null (used after a recoverable {@code 23505} race). */
    public void rollbackAndRelease(Connection conn, Savepoint savepoint) throws SQLException {
        if (savepoint == null) {
            return;
        }
        conn.rollback(savepoint);
        releaseIfPresent(conn, savepoint);
    }

    /** Rolls back and releases {@code savepoint} while attaching secondary failures as suppressed exceptions on {@code primary}. */
    public void rollbackAndReleaseOnError(Connection conn, Savepoint savepoint, SQLException primary) {
        if (savepoint == null) {
            return;
        }
        try {
            conn.rollback(savepoint);
        } catch (SQLException rollbackEx) {
            primary.addSuppressed(rollbackEx);
        }
        try {
            releaseIfPresent(conn, savepoint);
        } catch (SQLException releaseEx) {
            primary.addSuppressed(releaseEx);
        }
    }

    /** Replaces ISO control characters (including CR, LF, NUL, and C1) and Unicode line separators with {@code '?'} so untrusted keys cannot forge log lines. */
    public String sanitizeForLog(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = null;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') {
                if (out == null) {
                    out = new StringBuilder(value.length());
                    out.append(value, 0, i);
                }
                out.append('?');
            } else if (out != null) {
                out.append(ch);
            }
        }
        return out == null ? value : out.toString();
    }
}
