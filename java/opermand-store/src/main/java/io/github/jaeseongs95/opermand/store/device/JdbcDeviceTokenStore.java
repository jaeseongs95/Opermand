package io.github.jaeseongs95.opermand.store.device;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * Append-only JDBC implementation of {@link DeviceTokenStore} over {@code device_token} and {@code device_token_revocation} (stage 4 design B-2, V10).
 * Declares no transactions (Principles 4.4 / A-TX-BOUNDARY) and issues only {@code INSERT} and {@code SELECT}.
 */
@Repository
public class JdbcDeviceTokenStore implements DeviceTokenStore {

    private static final String INSERT_TOKEN_SQL = """
        INSERT INTO device_token (id, name, secret_sha256, created_at, created_by)
        VALUES (:id, :name, :secretSha256, :createdAt, :createdBy)
        """;

    private static final String FIND_BY_ID_SQL = """
        SELECT t.id, t.name, t.secret_sha256, t.created_at, t.created_by, r.revoked_at, r.revoked_by
        FROM device_token t
        LEFT JOIN device_token_revocation r ON r.token_id = t.id
        WHERE t.id = :id
        """;

    private static final String LIST_ALL_SQL = """
        SELECT t.id, t.name, t.created_at, r.revoked_at
        FROM device_token t
        LEFT JOIN device_token_revocation r ON r.token_id = t.id
        ORDER BY t.created_at ASC, t.id ASC
        """;

    private static final String INSERT_REVOCATION_IF_ABSENT_SQL = """
        INSERT INTO device_token_revocation (token_id, revoked_at, revoked_by)
        SELECT t.id, :revokedAt, :revokedBy
        FROM device_token t
        WHERE t.id = :id
          AND NOT EXISTS (SELECT 1 FROM device_token_revocation r WHERE r.token_id = t.id)
        """;

    private final JdbcClient jdbc;
    private final UtcTimestamps timestamps;

    public JdbcDeviceTokenStore(JdbcClient jdbc, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public void insert(DeviceToken token) {
        Objects.requireNonNull(token, "token");
        jdbc.sql(INSERT_TOKEN_SQL)
            .param("id", token.id().value())
            .param("name", token.name())
            .param("secretSha256", token.secretSha256().hex())
            .param("createdAt", timestamps.write(token.createdAt()))
            .param("createdBy", token.createdBy())
            .update();
    }

    @Override
    public Optional<DeviceToken> findById(DeviceTokenId id) {
        Objects.requireNonNull(id, "id");
        return jdbc.sql(FIND_BY_ID_SQL)
            .param("id", id.value())
            .query(this::mapToken)
            .optional();
    }

    @Override
    public List<DeviceTokenSummary> listAll() {
        return jdbc.sql(LIST_ALL_SQL)
            .query(this::mapSummary)
            .list();
    }

    @Override
    public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(revokedAt, "revokedAt");
        Objects.requireNonNull(revokedBy, "revokedBy");
        int inserted = jdbc.sql(INSERT_REVOCATION_IF_ABSENT_SQL)
            .param("id", id.value())
            .param("revokedAt", timestamps.write(revokedAt))
            .param("revokedBy", revokedBy)
            .update();
        return inserted == 1;
    }

    private DeviceToken mapToken(ResultSet rs, int rowNum) throws SQLException {
        return new DeviceToken(
            new DeviceTokenId(rs.getString("id")),
            rs.getString("name"),
            new DeviceTokenSecretDigest(rs.getString("secret_sha256")),
            readRequiredTimestamp(rs, "created_at"),
            rs.getString("created_by"),
            readNullableTimestamp(rs, "revoked_at"),
            rs.getString("revoked_by")
        );
    }

    private DeviceTokenSummary mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new DeviceTokenSummary(
            new DeviceTokenId(rs.getString("id")),
            rs.getString("name"),
            readRequiredTimestamp(rs, "created_at"),
            readNullableTimestamp(rs, "revoked_at")
        );
    }

    private Instant readRequiredTimestamp(ResultSet rs, String column) throws SQLException {
        java.time.LocalDateTime ldt = rs.getObject(column, java.time.LocalDateTime.class);
        return timestamps.read(Objects.requireNonNull(ldt, column));
    }

    private Instant readNullableTimestamp(ResultSet rs, String column) throws SQLException {
        java.time.LocalDateTime ldt = rs.getObject(column, java.time.LocalDateTime.class);
        return ldt == null ? null : timestamps.read(ldt);
    }
}
