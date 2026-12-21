package io.github.jaeseongs95.opermand.store.session;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;
import io.github.jaeseongs95.opermand.app.session.AdminSessionToken;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * JDBC implementation of {@link AdminSessionStore} over {@code admin_session_policy}, {@code admin_session_family},
 * and {@code admin_session_token} (V15) using portable ANSI SQL and {@link UtcTimestamps}.
 */
public class JdbcAdminSessionStore implements AdminSessionStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcAdminSessionStore.class);
    private static final int POLICY_ROW_ID = 1;
    private static final int MAX_CAUSE_DEPTH = 16;
    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";

    private static final String READ_POLICY_SQL = """
        SELECT ttl_minutes, updated_by, updated_at
        FROM admin_session_policy
        WHERE id = :id
        """;

    private static final String INSERT_POLICY_SQL = """
        INSERT INTO admin_session_policy (id, ttl_minutes, updated_by, updated_at)
        VALUES (:id, :ttlMinutes, :updatedBy, :updatedAt)
        """;

    private static final String INSERT_POLICY_PS_SQL = """
        INSERT INTO admin_session_policy (id, ttl_minutes, updated_by, updated_at)
        VALUES (?, ?, ?, ?)
        """;

    private static final String UPDATE_POLICY_SQL = """
        UPDATE admin_session_policy
        SET ttl_minutes = :ttlMinutes,
            updated_by = :updatedBy,
            updated_at = :updatedAt
        WHERE id = :id
        """;

    private static final String UPDATE_POLICY_PS_SQL = """
        UPDATE admin_session_policy
        SET ttl_minutes = ?,
            updated_by = ?,
            updated_at = ?
        WHERE id = ?
        """;

    private static final String INSERT_FAMILY_SQL = """
        INSERT INTO admin_session_family (
            family_id, principal_subject, auth_mode, config_fingerprint, csrf_token,
            client_family, client_hash, created_at, last_seen_at, auth_time,
            expires_at, revoked_at, revocation_reason
        ) VALUES (
            :familyId, :principalSubject, :authMode, :configFingerprint, :csrfToken,
            :clientFamily, :clientHash, :createdAt, :lastSeenAt, :authTime,
            :expiresAt, NULL, NULL
        )
        """;

    private static final String INSERT_TOKEN_SQL = """
        INSERT INTO admin_session_token (token_hash, family_id, issued_at, rotated_at)
        VALUES (:tokenHash, :familyId, :issuedAt, NULL)
        """;

    private static final String FIND_FAMILY_SQL = """
        SELECT family_id, principal_subject, auth_mode, config_fingerprint, csrf_token,
               client_family, client_hash, created_at, last_seen_at, auth_time,
               expires_at, revoked_at, revocation_reason
        FROM admin_session_family
        WHERE family_id = :familyId
        """;

    private static final String FIND_TOKEN_SQL = """
        SELECT token_hash, family_id, issued_at, rotated_at
        FROM admin_session_token
        WHERE token_hash = :tokenHash
        """;

    private static final String MARK_ROTATED_SQL = """
        UPDATE admin_session_token
        SET rotated_at = :rotatedAt
        WHERE token_hash = :tokenHash
          AND rotated_at IS NULL
          AND EXISTS (
              SELECT 1
              FROM admin_session_family f
              WHERE f.family_id = admin_session_token.family_id
                AND f.revoked_at IS NULL
                AND f.expires_at > :rotatedAt
          )
        """;

    private static final String TOUCH_FAMILY_SQL = """
        UPDATE admin_session_family
        SET last_seen_at = :lastSeenAt
        WHERE family_id = :familyId
          AND revoked_at IS NULL
          AND expires_at > :lastSeenAt
        """;

    private static final String UPDATE_AUTH_TIME_SQL = """
        UPDATE admin_session_family
        SET auth_time = :authTime,
            last_seen_at = :lastSeenAt
        WHERE family_id = :familyId
          AND revoked_at IS NULL
          AND expires_at > :lastSeenAt
        """;

    private static final String REVOKE_FAMILY_SQL = """
        UPDATE admin_session_family
        SET revoked_at = :revokedAt,
            revocation_reason = :reason
        WHERE family_id = :familyId
          AND revoked_at IS NULL
        """;

    private static final String REVOKE_ALL_LIVE_SQL = """
        UPDATE admin_session_family
        SET revoked_at = :revokedAt,
            revocation_reason = :reason
        WHERE revoked_at IS NULL
          AND expires_at > :revokedAt
        """;

    private static final String FIND_LIVE_FAMILIES_SQL = """
        SELECT family_id, principal_subject, auth_mode, config_fingerprint, csrf_token,
               client_family, client_hash, created_at, last_seen_at, auth_time,
               expires_at, revoked_at, revocation_reason
        FROM admin_session_family
        WHERE revoked_at IS NULL
          AND expires_at > :now
        ORDER BY last_seen_at DESC, family_id DESC
        """;

    private static final String PRUNE_TOKENS_SQL = """
        DELETE FROM admin_session_token
        WHERE family_id IN (
            SELECT family_id FROM admin_session_family
            WHERE expires_at <= :cutoff
               OR (revoked_at IS NOT NULL AND revoked_at <= :cutoff)
        )
        """;

    private static final String PRUNE_FAMILIES_SQL = """
        DELETE FROM admin_session_family
        WHERE (expires_at <= :cutoff
           OR (revoked_at IS NOT NULL AND revoked_at <= :cutoff))
          AND NOT EXISTS (
              SELECT 1 FROM admin_session_token t WHERE t.family_id = admin_session_family.family_id
          )
        """;

    private final JdbcClient jdbc;
    private final JdbcOperations jdbcOperations;
    private final UtcTimestamps timestamps;

    public JdbcAdminSessionStore(JdbcClient jdbc, UtcTimestamps timestamps) {
        this(jdbc, null, timestamps);
    }

    public JdbcAdminSessionStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.jdbcOperations = jdbcOperations;
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public Optional<AdminSessionPolicy> readPolicy() {
        return jdbc.sql(READ_POLICY_SQL)
            .param("id", POLICY_ROW_ID)
            .query((rs, _) -> mapPolicy(rs))
            .optional();
    }

    @Override
    public synchronized AdminSessionPolicy savePolicy(int ttlMinutes, String updatedBy, Instant updatedAt) {
        AdminSessionPolicy.validateTtlMinutes(ttlMinutes);
        Objects.requireNonNull(updatedAt, "updatedAt");
        int updated = jdbc.sql(UPDATE_POLICY_SQL)
            .param("id", POLICY_ROW_ID)
            .param("ttlMinutes", ttlMinutes)
            .param("updatedBy", updatedBy)
            .param("updatedAt", timestamps.write(updatedAt))
            .update();
        if (updated == 0) {
            LocalDateTime updatedAtTs = timestamps.write(updatedAt);
            if (jdbcOperations != null) {
                jdbcOperations.execute((ConnectionCallback<Void>) conn -> {
                    Savepoint savepoint = conn.getAutoCommit() ? null : conn.setSavepoint();
                    try (PreparedStatement insert = conn.prepareStatement(INSERT_POLICY_PS_SQL)) {
                        insert.setInt(1, POLICY_ROW_ID);
                        insert.setInt(2, ttlMinutes);
                        insert.setString(3, updatedBy);
                        insert.setObject(4, updatedAtTs, Types.TIMESTAMP);
                        insert.executeUpdate();
                        if (savepoint != null) {
                            releaseSavepointQuietly(conn, savepoint);
                        }
                    } catch (SQLException ex) {
                        if (UNIQUE_VIOLATION_SQL_STATE.equals(ex.getSQLState())) {
                            if (savepoint != null) {
                                conn.rollback(savepoint);
                                releaseSavepointQuietly(conn, savepoint);
                            }
                            try (PreparedStatement update = conn.prepareStatement(UPDATE_POLICY_PS_SQL)) {
                                update.setInt(1, ttlMinutes);
                                update.setString(2, updatedBy);
                                update.setObject(3, updatedAtTs, Types.TIMESTAMP);
                                update.setInt(4, POLICY_ROW_ID);
                                update.executeUpdate();
                            }
                        } else {
                            rollbackAndReleaseOnError(conn, savepoint, ex);
                            throw ex;
                        }
                    }
                    return null;
                });
            } else {
                try {
                    jdbc.sql(INSERT_POLICY_SQL)
                        .param("id", POLICY_ROW_ID)
                        .param("ttlMinutes", ttlMinutes)
                        .param("updatedBy", updatedBy)
                        .param("updatedAt", updatedAtTs)
                        .update();
                } catch (DuplicateKeyException concurrent) {
                    updatePolicyWithJdbcClient(ttlMinutes, updatedBy, updatedAtTs);
                } catch (DataIntegrityViolationException ex) {
                    if (hasUniqueViolationSqlState(ex)) {
                        updatePolicyWithJdbcClient(ttlMinutes, updatedBy, updatedAtTs);
                    } else {
                        throw ex;
                    }
                }
            }
        }
        return readPolicy().orElseThrow(() -> new IllegalStateException("admin_session_policy missing after save"));
    }

    private void updatePolicyWithJdbcClient(int ttlMinutes, String updatedBy, LocalDateTime updatedAtTs) {
        jdbc.sql(UPDATE_POLICY_SQL)
            .param("id", POLICY_ROW_ID)
            .param("ttlMinutes", ttlMinutes)
            .param("updatedBy", updatedBy)
            .param("updatedAt", updatedAtTs)
            .update();
    }

    private static void rollbackAndReleaseOnError(java.sql.Connection conn, Savepoint savepoint, SQLException primary) {
        if (savepoint == null) {
            return;
        }
        try {
            conn.rollback(savepoint);
        } catch (SQLException rollbackEx) {
            primary.addSuppressed(rollbackEx);
        }
        try {
            releaseSavepointQuietly(conn, savepoint);
        } catch (SQLException releaseEx) {
            primary.addSuppressed(releaseEx);
        }
    }

    private static boolean hasUniqueViolationSqlState(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sqlEx && UNIQUE_VIOLATION_SQL_STATE.equals(sqlEx.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void releaseSavepointQuietly(java.sql.Connection conn, Savepoint savepoint) throws SQLException {
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLFeatureNotSupportedException ex) {
            LOG.debug("Savepoint release is unsupported by JDBC driver; commit cleans up", ex);
        }
    }

    @Override
    public void insertFamily(AdminSessionFamily family) {
        Objects.requireNonNull(family, "family");
        jdbc.sql(INSERT_FAMILY_SQL)
            .param("familyId", family.familyId())
            .param("principalSubject", family.principalSubject())
            .param("authMode", family.authMode())
            .param("configFingerprint", family.configFingerprint())
            .param("csrfToken", family.csrfToken())
            .param("clientFamily", family.clientFamily())
            .param("clientHash", family.clientHash())
            .param("createdAt", timestamps.write(family.createdAt()))
            .param("lastSeenAt", timestamps.write(family.lastSeenAt()))
            .param("authTime", timestamps.write(family.authTime()))
            .param("expiresAt", timestamps.write(family.expiresAt()))
            .update();
    }

    @Override
    public void insertToken(AdminSessionToken token) {
        Objects.requireNonNull(token, "token");
        jdbc.sql(INSERT_TOKEN_SQL)
            .param("tokenHash", token.tokenHash())
            .param("familyId", token.familyId())
            .param("issuedAt", timestamps.write(token.issuedAt()))
            .update();
    }

    @Override
    public Optional<AdminSessionFamily> findFamily(String familyId) {
        if (familyId == null || familyId.isBlank()) {
            return Optional.empty();
        }
        return jdbc.sql(FIND_FAMILY_SQL)
            .param("familyId", familyId)
            .query((rs, _) -> mapFamily(rs))
            .optional();
    }

    @Override
    public Optional<AdminSessionToken> findToken(String tokenHash) {
        if (tokenHash == null || tokenHash.isBlank()) {
            return Optional.empty();
        }
        return jdbc.sql(FIND_TOKEN_SQL)
            .param("tokenHash", tokenHash)
            .query((rs, _) -> mapToken(rs))
            .optional();
    }

    @Override
    public boolean markTokenRotated(String tokenHash, Instant rotatedAt) {
        Objects.requireNonNull(tokenHash, "tokenHash");
        Objects.requireNonNull(rotatedAt, "rotatedAt");
        return jdbc.sql(MARK_ROTATED_SQL)
            .param("tokenHash", tokenHash)
            .param("rotatedAt", timestamps.write(rotatedAt))
            .update() == 1;
    }

    @Override
    public boolean touchFamily(String familyId, Instant lastSeenAt) {
        Objects.requireNonNull(familyId, "familyId");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        return jdbc.sql(TOUCH_FAMILY_SQL)
            .param("familyId", familyId)
            .param("lastSeenAt", timestamps.write(lastSeenAt))
            .update() > 0;
    }

    @Override
    public boolean updateAuthTime(String familyId, Instant authTime, Instant lastSeenAt) {
        Objects.requireNonNull(familyId, "familyId");
        Objects.requireNonNull(authTime, "authTime");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        return jdbc.sql(UPDATE_AUTH_TIME_SQL)
            .param("familyId", familyId)
            .param("authTime", timestamps.write(authTime))
            .param("lastSeenAt", timestamps.write(lastSeenAt))
            .update() > 0;
    }

    @Override
    public boolean revokeFamily(String familyId, Instant revokedAt, AdminSessionRevocationReason reason) {
        if (familyId == null || familyId.isBlank()) {
            return false;
        }
        Objects.requireNonNull(revokedAt, "revokedAt");
        Objects.requireNonNull(reason, "reason");
        return jdbc.sql(REVOKE_FAMILY_SQL)
            .param("familyId", familyId)
            .param("revokedAt", timestamps.write(revokedAt))
            .param("reason", reason.wire())
            .update() > 0;
    }

    @Override
    public int revokeAllLive(Instant revokedAt, AdminSessionRevocationReason reason) {
        Objects.requireNonNull(revokedAt, "revokedAt");
        Objects.requireNonNull(reason, "reason");
        return jdbc.sql(REVOKE_ALL_LIVE_SQL)
            .param("revokedAt", timestamps.write(revokedAt))
            .param("reason", reason.wire())
            .update();
    }

    @Override
    public List<AdminSessionFamily> findLiveFamilies(Instant now) {
        Objects.requireNonNull(now, "now");
        return jdbc.sql(FIND_LIVE_FAMILIES_SQL)
            .param("now", timestamps.write(now))
            .query((rs, _) -> mapFamily(rs))
            .list();
    }

    /**
     * Deletes expired/revoked tokens followed by empty expired/revoked families.
     * Callers must wrap invocations in a single database transaction for strict atomicity; this store declares no
     * transactions directly per architectural boundary rules. The {@code NOT EXISTS} guard prevents foreign-key
     * failures if a concurrent writer inserts a token between the two statements in a non-transactional call.
     */
    @Override
    public int pruneExpired(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        LocalDateTime cutoffTs = timestamps.write(cutoff);
        jdbc.sql(PRUNE_TOKENS_SQL).param("cutoff", cutoffTs).update();
        return jdbc.sql(PRUNE_FAMILIES_SQL).param("cutoff", cutoffTs).update();
    }

    private AdminSessionFamily mapFamily(ResultSet rs) throws SQLException {
        LocalDateTime revoked = rs.getObject("revoked_at", LocalDateTime.class);
        return new AdminSessionFamily(
            rs.getString("family_id"),
            rs.getString("principal_subject"),
            rs.getString("auth_mode"),
            rs.getString("config_fingerprint"),
            rs.getString("csrf_token"),
            rs.getString("client_family"),
            rs.getString("client_hash"),
            timestamps.read(rs.getObject("created_at", LocalDateTime.class)),
            timestamps.read(rs.getObject("last_seen_at", LocalDateTime.class)),
            timestamps.read(rs.getObject("auth_time", LocalDateTime.class)),
            timestamps.read(rs.getObject("expires_at", LocalDateTime.class)),
            revoked != null ? timestamps.read(revoked) : null,
            rs.getString("revocation_reason")
        );
    }

    private AdminSessionToken mapToken(ResultSet rs) throws SQLException {
        LocalDateTime rotated = rs.getObject("rotated_at", LocalDateTime.class);
        return new AdminSessionToken(
            rs.getString("token_hash"),
            rs.getString("family_id"),
            timestamps.read(rs.getObject("issued_at", LocalDateTime.class)),
            rotated != null ? timestamps.read(rotated) : null
        );
    }

    private AdminSessionPolicy mapPolicy(ResultSet rs) throws SQLException {
        LocalDateTime updatedAt = rs.getObject("updated_at", LocalDateTime.class);
        return new AdminSessionPolicy(
            rs.getInt("ttl_minutes"),
            rs.getString("updated_by"),
            updatedAt != null ? timestamps.read(updatedAt) : Instant.EPOCH
        );
    }
}
