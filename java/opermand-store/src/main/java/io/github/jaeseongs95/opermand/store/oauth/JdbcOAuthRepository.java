package io.github.jaeseongs95.opermand.store.oauth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Portable 7-DBMS JDBC implementation of {@link OAuthRepository}.
 * Owns no transaction or savepoint boundaries ({@code A-TX-BOUNDARY}).
 */
public class JdbcOAuthRepository implements OAuthRepository {

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    private static final String FIND_VERIFY_ONLY_KEYS_READY_TO_RETIRE_SQL = """
        SELECT key_id
        FROM oauth_signing_key
        WHERE key_state = 'VERIFY_ONLY'
          AND retire_requested_at IS NOT NULL
          AND retire_requested_at <= :before
        ORDER BY key_id
        """;

    private static final int MAX_SIGNING_KEYS = 256;
    private static final int MAX_CLIENTS = 10_000;
    private static final int MAX_ACTIVE_TOKEN_FAMILIES = 10_000;

    public static final String FIND_PRUNABLE_REFRESH_TOKEN_HASHES_SQL = """
        SELECT token_hash FROM (
            SELECT r.token_hash
            FROM oauth_refresh_token r
            JOIN oauth_token_family f ON f.family_id = r.family_id
            WHERE f.revoked_at IS NOT NULL AND f.revoked_at <= :cutoff
            UNION ALL
            SELECT r.token_hash
            FROM oauth_refresh_token r
            JOIN oauth_token_family f ON f.family_id = r.family_id
            WHERE f.revoked_at IS NULL AND f.expires_at <= :cutoff
            UNION ALL
            SELECT r.token_hash
            FROM oauth_refresh_token r
            JOIN oauth_token_family f ON f.family_id = r.family_id
            WHERE f.revoked_at IS NOT NULL AND f.revoked_at > :cutoff AND f.expires_at <= :cutoff
            UNION ALL
            SELECT r.token_hash
            FROM oauth_refresh_token r
            JOIN oauth_token_family f ON f.family_id = r.family_id
            WHERE r.rotated_at IS NOT NULL AND r.rotated_at <= :cutoff
              AND f.revoked_at IS NULL AND f.expires_at > :cutoff
            UNION ALL
            SELECT r.token_hash
            FROM oauth_refresh_token r
            JOIN oauth_token_family f ON f.family_id = r.family_id
            WHERE r.rotated_at IS NOT NULL AND r.rotated_at <= :cutoff
              AND f.revoked_at IS NOT NULL AND f.revoked_at > :cutoff AND f.expires_at > :cutoff
        ) prunable_rt
        ORDER BY token_hash
        """;

    public static final String FIND_PRUNABLE_TOKEN_FAMILY_IDS_SQL = """
        SELECT family_id FROM (
            SELECT f.family_id
            FROM oauth_token_family f
            WHERE f.revoked_at IS NOT NULL AND f.revoked_at <= :cutoff
              AND NOT EXISTS (SELECT 1 FROM oauth_refresh_token r WHERE r.family_id = f.family_id)
            UNION ALL
            SELECT f.family_id
            FROM oauth_token_family f
            WHERE f.revoked_at IS NULL AND f.expires_at <= :cutoff
              AND NOT EXISTS (SELECT 1 FROM oauth_refresh_token r WHERE r.family_id = f.family_id)
            UNION ALL
            SELECT f.family_id
            FROM oauth_token_family f
            WHERE f.revoked_at IS NOT NULL AND f.revoked_at > :cutoff AND f.expires_at <= :cutoff
              AND NOT EXISTS (SELECT 1 FROM oauth_refresh_token r WHERE r.family_id = f.family_id)
        ) prunable_tfam
        ORDER BY family_id
        """;

    private static final String FIND_PRUNABLE_AUTH_CODE_IDS_SQL = """
        SELECT id FROM (
            SELECT id
            FROM oauth_auth_code
            WHERE expires_at IS NOT NULL AND expires_at <= :cutoff
            UNION ALL
            SELECT id
            FROM oauth_auth_code
            WHERE expires_at IS NULL AND handoff_expires_at <= :cutoff
        ) prunable_acode
        ORDER BY id
        """;

    private static final String FIND_PRUNABLE_UNUSED_DCR_CLIENT_IDS_SQL = """
        SELECT c.client_id
        FROM oauth_client c
        WHERE c.reg_kind = 'DCR'
          AND c.revoked_at IS NOT NULL
          AND c.revoked_at <= :before
          AND c.first_authorized_at IS NULL
          AND NOT EXISTS (SELECT 1 FROM oauth_auth_code a WHERE a.client_id = c.client_id)
          AND NOT EXISTS (SELECT 1 FROM oauth_token_family f WHERE f.client_id = c.client_id)
        ORDER BY c.client_id
        """;

    private static final String FIND_UNUSED_DCR_CLIENT_IDS_TO_REVOKE_SQL = """
        SELECT c.client_id
        FROM oauth_client c
        WHERE c.reg_kind = 'DCR'
          AND c.revoked_at IS NULL
          AND c.first_authorized_at IS NULL
          AND c.created_at <= :before
          AND NOT EXISTS (SELECT 1 FROM oauth_auth_code a WHERE a.client_id = c.client_id AND a.code_hash IS NOT NULL)
          AND NOT EXISTS (SELECT 1 FROM oauth_auth_code a WHERE a.client_id = c.client_id AND a.handed_off_at IS NULL AND a.handoff_expires_at > :now)
          AND NOT EXISTS (SELECT 1 FROM oauth_token_family f WHERE f.client_id = c.client_id)
        ORDER BY c.client_id
        """;

    private final NamedParameterJdbcTemplate jdbc;
    private final UtcTimestamps timestamps;
    private final JsonMapper jsonMapper;
    private final SqlBuilder sqlBuilder;

    public JdbcOAuthRepository(
        NamedParameterJdbcTemplate jdbc,
        UtcTimestamps timestamps,
        JsonMapper jsonMapper,
        SqlBuilder sqlBuilder
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.sqlBuilder = Objects.requireNonNull(sqlBuilder, "sqlBuilder");
    }

    // ---- Signing keys ----

    @Override
    public List<SigningKeyRow> listSigningKeys() {
        return queryLimited(
            "SELECT key_id, public_key, key_state, created_at, retire_requested_at, retired_at "
                + "FROM oauth_signing_key ORDER BY created_at DESC, key_id",
            new MapSqlParameterSource(),
            MAX_SIGNING_KEYS,
            (rs, _) -> mapSigningKey(rs)
        );
    }

    @Override
    public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) {
        List<SigningKeyRow> rows = jdbc.query(
            "SELECT key_id, public_key, key_state, created_at, retire_requested_at, retired_at "
                + "FROM oauth_signing_key WHERE key_id = :keyId",
            new MapSqlParameterSource("keyId", keyId.value()),
            (rs, _) -> mapSigningKey(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public void insertSigningKey(SigningKeyRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("keyId", row.keyId().value())
            .addValue("publicKey", row.publicKeyBase64Url())
            .addValue("keyState", row.state().name())
            .addValue("activeFlag", row.state() == OAuthKeyState.ACTIVE ? 1 : null)
            .addValue("createdAt", timestamps.write(row.createdAt()))
            .addValue("retireRequestedAt", writeNullable(row.retireRequestedAt()))
            .addValue("retiredAt", writeNullable(row.retiredAt()));
        jdbc.update(
            "INSERT INTO oauth_signing_key (key_id, public_key, key_state, active_flag, created_at, retire_requested_at, retired_at) "
                + "VALUES (:keyId, :publicKey, :keyState, :activeFlag, :createdAt, :retireRequestedAt, :retiredAt)",
            params
        );
    }

    @Override
    public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
        return jdbc.update(
            "UPDATE oauth_signing_key SET key_state = 'VERIFY_ONLY', active_flag = NULL, retire_requested_at = :now "
                + "WHERE key_id = :keyId AND key_state = 'ACTIVE'",
            new MapSqlParameterSource()
                .addValue("keyId", keyId.value())
                .addValue("now", timestamps.write(retireRequestedAt))
        );
    }

    @Override
    public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
        return jdbc.update(
            "UPDATE oauth_signing_key SET key_state = 'RETIRED', active_flag = NULL, retired_at = :now "
                + "WHERE key_id = :keyId AND key_state = 'VERIFY_ONLY'",
            new MapSqlParameterSource()
                .addValue("keyId", keyId.value())
                .addValue("now", timestamps.write(retiredAt))
        );
    }

    @Override
    public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
        return jdbc.update(
            "UPDATE oauth_signing_key SET key_state = 'RETIRED', active_flag = NULL, "
                + "retire_requested_at = COALESCE(retire_requested_at, :now), retired_at = :now "
                + "WHERE key_id = :keyId AND key_state <> 'RETIRED'",
            new MapSqlParameterSource()
                .addValue("keyId", keyId.value())
                .addValue("now", timestamps.write(retiredAt))
        );
    }

    @Override
    public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant retireRequestedBefore, int limit) {
        return queryLimited(
            FIND_VERIFY_ONLY_KEYS_READY_TO_RETIRE_SQL,
            new MapSqlParameterSource("before", timestamps.write(retireRequestedBefore)),
            limit,
            (rs, _) -> new OAuthKeyId(rs.getString("key_id"))
        );
    }

    // ---- Clients ----

    @Override
    public List<ClientRow> listClients() {
        return queryLimited(
            "SELECT client_id, secret_hash, client_name, redirect_uris_json, reg_kind, auth_method, "
                + "created_at, created_by, revoked_at, revoked_by, first_authorized_at "
                + "FROM oauth_client ORDER BY created_at DESC, client_id",
            new MapSqlParameterSource(),
            MAX_CLIENTS,
            (rs, _) -> mapClient(rs)
        );
    }

    @Override
    public Optional<ClientRow> findClient(OAuthClientId clientId) {
        List<ClientRow> rows = jdbc.query(
            "SELECT client_id, secret_hash, client_name, redirect_uris_json, reg_kind, auth_method, "
                + "created_at, created_by, revoked_at, revoked_by, first_authorized_at "
                + "FROM oauth_client WHERE client_id = :clientId",
            new MapSqlParameterSource("clientId", clientId.value()),
            (rs, _) -> mapClient(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public long countActiveDcrClients() {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM oauth_client WHERE reg_kind = 'DCR' AND revoked_at IS NULL",
            new MapSqlParameterSource(),
            Long.class
        );
        return count == null ? 0L : count;
    }

    @Override
    public void insertClient(ClientRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("clientId", row.clientId().value())
            .addValue("secretHash", row.secretHash())
            .addValue("clientName", row.clientName())
            .addValue("redirectUrisJson", jsonMapper.writeValueAsString(row.redirectUris()))
            .addValue("regKind", row.registrationKind().name())
            .addValue("authMethod", row.authMethod().name())
            .addValue("createdAt", timestamps.write(row.createdAt()))
            .addValue("createdBy", row.createdBy())
            .addValue("revokedAt", writeNullable(row.revokedAt()))
            .addValue("revokedBy", row.revokedBy())
            .addValue("firstAuthorizedAt", writeNullable(row.firstAuthorizedAt()));
        jdbc.update(
            "INSERT INTO oauth_client (client_id, secret_hash, client_name, redirect_uris_json, reg_kind, auth_method, "
                + "created_at, created_by, revoked_at, revoked_by, first_authorized_at) "
                + "VALUES (:clientId, :secretHash, :clientName, :redirectUrisJson, :regKind, :authMethod, "
                + ":createdAt, :createdBy, :revokedAt, :revokedBy, :firstAuthorizedAt)",
            params
        );
    }

    @Override
    public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) {
        return jdbc.update(
            "UPDATE oauth_client SET client_name = :clientName, redirect_uris_json = :redirectUrisJson "
                + "WHERE client_id = :clientId AND reg_kind = 'MANUAL' AND revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("clientName", clientName)
                .addValue("redirectUrisJson", jsonMapper.writeValueAsString(redirectUris))
        );
    }

    @Override
    public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
        return jdbc.update(
            "UPDATE oauth_client SET revoked_at = :now, revoked_by = :by "
                + "WHERE client_id = :clientId AND revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(revokedAt))
                .addValue("by", revokedBy)
        );
    }

    @Override
    public int markClientAuthorizedIfFirst(OAuthClientId clientId, Instant authorizedAt) {
        return jdbc.update(
            "UPDATE oauth_client SET first_authorized_at = :at "
                + "WHERE client_id = :clientId AND first_authorized_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("at", timestamps.write(authorizedAt))
        );
    }

    @Override
    public int revokeUnusedDcrClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
        return jdbc.update(
            "UPDATE oauth_client SET revoked_at = :now, revoked_by = :by "
                + "WHERE client_id = :clientId AND reg_kind = 'DCR' AND revoked_at IS NULL AND first_authorized_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(revokedAt))
                .addValue("by", revokedBy)
        );
    }

    // ---- Authorization codes / handoffs ----

    @Override
    public long countPendingHandoffs(Instant now) {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM oauth_auth_code WHERE handed_off_at IS NULL AND handoff_expires_at > :now",
            new MapSqlParameterSource("now", timestamps.write(now)),
            Long.class
        );
        return count == null ? 0L : count;
    }

    @Override
    public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM oauth_auth_code WHERE client_id = :clientId AND handed_off_at IS NULL AND handoff_expires_at > :now",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(now)),
            Long.class
        );
        return count == null ? 0L : count;
    }

    @Override
    public void insertHandoff(AuthCodeRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", row.id().value())
            .addValue("handoffHash", row.handoffHash())
            .addValue("codeHash", row.codeHash())
            .addValue("clientId", row.clientId().value())
            .addValue("ownerId", row.ownerId())
            .addValue("approvedBy", row.approvedBy())
            .addValue("redirectUri", row.redirectUri())
            .addValue("clientState", row.clientState())
            .addValue("codeChallenge", row.codeChallenge())
            .addValue("resourceUri", row.resourceUri())
            .addValue("grantedScopes", row.grantedScopes())
            .addValue("issuedAt", timestamps.write(row.issuedAt()))
            .addValue("handoffExpiresAt", timestamps.write(row.handoffExpiresAt()))
            .addValue("handedOffAt", writeNullable(row.handedOffAt()))
            .addValue("expiresAt", writeNullable(row.expiresAt()))
            .addValue("consumedAt", writeNullable(row.consumedAt()))
            .addValue("familyId", row.familyId());
        jdbc.update(
            "INSERT INTO oauth_auth_code (id, handoff_hash, code_hash, client_id, owner_id, approved_by, "
                + "redirect_uri, client_state, code_challenge, resource_uri, granted_scopes, issued_at, "
                + "handoff_expires_at, handed_off_at, expires_at, consumed_at, family_id) "
                + "VALUES (:id, :handoffHash, :codeHash, :clientId, :ownerId, :approvedBy, "
                + ":redirectUri, :clientState, :codeChallenge, :resourceUri, :grantedScopes, :issuedAt, "
                + ":handoffExpiresAt, :handedOffAt, :expiresAt, :consumedAt, :familyId)",
            params
        );
    }

    @Override
    public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) {
        List<AuthCodeRow> rows = jdbc.query(
            "SELECT id, handoff_hash, code_hash, client_id, owner_id, approved_by, redirect_uri, client_state, "
                + "code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at, handed_off_at, "
                + "expires_at, consumed_at, family_id FROM oauth_auth_code WHERE handoff_hash = :hash",
            new MapSqlParameterSource("hash", handoffHash),
            (rs, _) -> mapAuthCode(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public boolean existsUnconsumedHandoff(String handoffHash, Instant now) {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM oauth_auth_code "
                + "WHERE handoff_hash = :hash AND handed_off_at IS NULL AND handoff_expires_at > :now",
            new MapSqlParameterSource()
                .addValue("hash", handoffHash)
                .addValue("now", timestamps.write(now)),
            Long.class
        );
        return count != null && count > 0L;
    }

    @Override
    public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) {
        List<AuthCodeRow> rows = jdbc.query(
            "SELECT id, handoff_hash, code_hash, client_id, owner_id, approved_by, redirect_uri, client_state, "
                + "code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at, handed_off_at, "
                + "expires_at, consumed_at, family_id FROM oauth_auth_code WHERE code_hash = :hash",
            new MapSqlParameterSource("hash", codeHash),
            (rs, _) -> mapAuthCode(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) {
        List<AuthCodeRow> rows = jdbc.query(
            "SELECT id, handoff_hash, code_hash, client_id, owner_id, approved_by, redirect_uri, client_state, "
                + "code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at, handed_off_at, "
                + "expires_at, consumed_at, family_id FROM oauth_auth_code WHERE id = :id",
            new MapSqlParameterSource("id", id.value()),
            (rs, _) -> mapAuthCode(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public int consumeHandoffAndIssueCode(
        String handoffHash,
        Instant now,
        String codeHash,
        String ownerId,
        String approvedBy,
        Instant codeExpiresAt
    ) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET handed_off_at = :now, code_hash = :codeHash, owner_id = :ownerId, "
                + "approved_by = :approvedBy, expires_at = :codeExp "
                + "WHERE handoff_hash = :hash AND handed_off_at IS NULL AND handoff_expires_at > :now "
                + "AND EXISTS (SELECT 1 FROM oauth_client c WHERE c.client_id = oauth_auth_code.client_id AND c.revoked_at IS NULL)",
            new MapSqlParameterSource()
                .addValue("hash", handoffHash)
                .addValue("now", timestamps.write(now))
                .addValue("codeHash", codeHash)
                .addValue("ownerId", ownerId)
                .addValue("approvedBy", approvedBy)
                .addValue("codeExp", timestamps.write(codeExpiresAt))
        );
    }

    @Override
    public int consumeHandoffDenied(String handoffHash, Instant now, String deniedBy) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET handed_off_at = :now, approved_by = :deniedBy "
                + "WHERE handoff_hash = :hash AND handed_off_at IS NULL AND handoff_expires_at > :now",
            new MapSqlParameterSource()
                .addValue("hash", handoffHash)
                .addValue("now", timestamps.write(now))
                .addValue("deniedBy", deniedBy)
        );
    }

    @Override
    public int denyAllPendingHandoffs(Instant now, String deniedBy) {
        // Inclusive >= :now so revocation sweeps fail closed on exact-tick expiry boundaries while live lookups require > :now.
        return jdbc.update(
            "UPDATE oauth_auth_code SET handed_off_at = :now, approved_by = :deniedBy "
                + "WHERE handed_off_at IS NULL AND handoff_expires_at >= :now",
            new MapSqlParameterSource()
                .addValue("now", timestamps.write(now))
                .addValue("deniedBy", deniedBy)
        );
    }

    @Override
    public int denyPendingHandoffsByClient(OAuthClientId clientId, Instant now, String deniedBy) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET handed_off_at = :now, approved_by = :deniedBy "
                + "WHERE client_id = :clientId AND handed_off_at IS NULL AND handoff_expires_at >= :now",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(now))
                .addValue("deniedBy", deniedBy)
        );
    }

    @Override
    public int invalidateAllUnconsumedAuthCodes(Instant now) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET consumed_at = :now "
                + "WHERE code_hash IS NOT NULL AND consumed_at IS NULL",
            new MapSqlParameterSource("now", timestamps.write(now))
        );
    }

    @Override
    public int invalidateUnconsumedAuthCodesByClient(OAuthClientId clientId, Instant now) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET consumed_at = :now "
                + "WHERE client_id = :clientId AND code_hash IS NOT NULL AND consumed_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(now))
        );
    }

    @Override
    public int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId familyId) {
        return jdbc.update(
            "UPDATE oauth_auth_code SET consumed_at = :now, family_id = :familyId "
                + "WHERE id = :id AND consumed_at IS NULL AND expires_at > :now "
                + "AND EXISTS (SELECT 1 FROM oauth_client c WHERE c.client_id = oauth_auth_code.client_id AND c.revoked_at IS NULL)",
            new MapSqlParameterSource()
                .addValue("id", id.value())
                .addValue("now", timestamps.write(now))
                .addValue("familyId", familyId.value())
        );
    }

    // ---- Token families & refresh tokens ----

    @Override
    public void insertTokenFamily(TokenFamilyRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("familyId", row.familyId().value())
            .addValue("clientId", row.clientId().value())
            .addValue("ownerId", row.ownerId())
            .addValue("resourceUri", row.resourceUri())
            .addValue("grantedScopes", row.grantedScopes())
            .addValue("approvedBy", row.approvedBy())
            .addValue("createdAt", timestamps.write(row.createdAt()))
            .addValue("refreshedAt", writeNullable(row.refreshedAt()))
            .addValue("expiresAt", timestamps.write(row.expiresAt()))
            .addValue("revokedAt", writeNullable(row.revokedAt()))
            .addValue("revokedBy", row.revokedBy())
            .addValue("revocationReason", row.revocationReason() == null ? null : row.revocationReason().name());
        jdbc.update(
            "INSERT INTO oauth_token_family (family_id, client_id, owner_id, resource_uri, granted_scopes, "
                + "approved_by, created_at, refreshed_at, expires_at, revoked_at, revoked_by, revocation_reason) "
                + "VALUES (:familyId, :clientId, :ownerId, :resourceUri, :grantedScopes, "
                + ":approvedBy, :createdAt, :refreshedAt, :expiresAt, :revokedAt, :revokedBy, :revocationReason)",
            params
        );
    }

    @Override
    public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) {
        List<TokenFamilyRow> rows = jdbc.query(
            "SELECT family_id, client_id, owner_id, resource_uri, granted_scopes, approved_by, "
                + "created_at, refreshed_at, expires_at, revoked_at, revoked_by, revocation_reason "
                + "FROM oauth_token_family WHERE family_id = :familyId",
            new MapSqlParameterSource("familyId", familyId.value()),
            (rs, _) -> mapTokenFamily(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM oauth_token_family f "
                + "JOIN oauth_client c ON c.client_id = f.client_id "
                + "WHERE f.family_id = :familyId AND f.revoked_at IS NULL AND f.expires_at > :now AND c.revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("familyId", familyId.value())
                .addValue("now", timestamps.write(now)),
            Long.class
        );
        return count != null && count > 0L;
    }

    @Override
    public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) {
        return queryLimited(
            "SELECT f.family_id, f.client_id, f.owner_id, f.resource_uri, f.granted_scopes, f.approved_by, "
                + "f.created_at, f.refreshed_at, f.expires_at, f.revoked_at, f.revoked_by, f.revocation_reason "
                + "FROM oauth_token_family f "
                + "JOIN oauth_client c ON c.client_id = f.client_id "
                + "WHERE f.revoked_at IS NULL AND f.expires_at > :now AND c.revoked_at IS NULL "
                + "ORDER BY f.created_at DESC, f.family_id",
            new MapSqlParameterSource("now", timestamps.write(now)),
            MAX_ACTIVE_TOKEN_FAMILIES,
            (rs, _) -> mapTokenFamily(rs)
        );
    }

    @Override
    public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt) {
        return jdbc.update(
            "UPDATE oauth_token_family SET refreshed_at = :refreshedAt, expires_at = :newExpiresAt "
                + "WHERE family_id = :familyId AND revoked_at IS NULL "
                + "AND EXISTS (SELECT 1 FROM oauth_client c WHERE c.client_id = oauth_token_family.client_id AND c.revoked_at IS NULL)",
            new MapSqlParameterSource()
                .addValue("familyId", familyId.value())
                .addValue("refreshedAt", timestamps.write(refreshedAt))
                .addValue("newExpiresAt", timestamps.write(newExpiresAt))
        );
    }

    @Override
    public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
        return jdbc.update(
            "UPDATE oauth_token_family SET revoked_at = :now, revoked_by = :by, revocation_reason = :reason "
                + "WHERE family_id = :familyId AND revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("familyId", familyId.value())
                .addValue("now", timestamps.write(revokedAt))
                .addValue("by", revokedBy)
                .addValue("reason", reason.name())
        );
    }

    @Override
    public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
        return jdbc.update(
            "UPDATE oauth_token_family SET revoked_at = :now, revoked_by = :by, revocation_reason = :reason "
                + "WHERE client_id = :clientId AND revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("clientId", clientId.value())
                .addValue("now", timestamps.write(revokedAt))
                .addValue("by", revokedBy)
                .addValue("reason", reason.name())
        );
    }

    @Override
    public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
        return jdbc.update(
            "UPDATE oauth_token_family SET revoked_at = :now, revoked_by = :by, revocation_reason = :reason "
                + "WHERE revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("now", timestamps.write(revokedAt))
                .addValue("by", revokedBy)
                .addValue("reason", reason.name())
        );
    }

    @Override
    public void insertRefreshToken(RefreshTokenRow row) {
        jdbc.update(
            "INSERT INTO oauth_refresh_token (token_hash, family_id, issued_at, rotated_at) "
                + "VALUES (:tokenHash, :familyId, :issuedAt, :rotatedAt)",
            new MapSqlParameterSource()
                .addValue("tokenHash", row.tokenHash())
                .addValue("familyId", row.familyId().value())
                .addValue("issuedAt", timestamps.write(row.issuedAt()))
                .addValue("rotatedAt", writeNullable(row.rotatedAt()))
        );
    }

    @Override
    public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) {
        List<RefreshTokenRow> rows = jdbc.query(
            "SELECT token_hash, family_id, issued_at, rotated_at FROM oauth_refresh_token WHERE token_hash = :hash",
            new MapSqlParameterSource("hash", tokenHash),
            (rs, _) -> mapRefreshToken(rs)
        );
        return rows.stream().findFirst();
    }

    @Override
    public int rotateRefreshTokenIfActive(String tokenHash, Instant now) {
        return jdbc.update(
            "UPDATE oauth_refresh_token SET rotated_at = :now "
                + "WHERE token_hash = :hash AND rotated_at IS NULL "
                + "AND EXISTS (SELECT 1 FROM oauth_token_family f "
                + "JOIN oauth_client c ON c.client_id = f.client_id "
                + "WHERE f.family_id = oauth_refresh_token.family_id AND f.revoked_at IS NULL AND f.expires_at > :now AND c.revoked_at IS NULL)",
            new MapSqlParameterSource()
                .addValue("hash", tokenHash)
                .addValue("now", timestamps.write(now))
        );
    }

    // ---- Pruner batch selectors & deleters ----

    @Override
    public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) {
        return queryLimited(
            FIND_PRUNABLE_REFRESH_TOKEN_HASHES_SQL,
            new MapSqlParameterSource("cutoff", timestamps.write(cutoff)),
            limit,
            (rs, _) -> rs.getString(1)
        );
    }

    private int deleteByIdsChunked(String sql, String paramName, List<String> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (int start = 0; start < ids.size(); start += 500) {
            List<String> slice = ids.subList(start, Math.min(start + 500, ids.size()));
            total += jdbc.update(sql, new MapSqlParameterSource(paramName, slice));
        }
        return total;
    }

    @Override
    public int deleteRefreshTokensByHashes(List<String> hashes) {
        return deleteByIdsChunked("DELETE FROM oauth_refresh_token WHERE token_hash IN (:hashes)", "hashes", hashes);
    }

    @Override
    public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) {
        return queryLimited(
            FIND_PRUNABLE_TOKEN_FAMILY_IDS_SQL,
            new MapSqlParameterSource("cutoff", timestamps.write(cutoff)),
            limit,
            (rs, _) -> rs.getString(1)
        );
    }

    @Override
    public int deleteTokenFamiliesByIds(List<String> familyIds) {
        return deleteByIdsChunked("DELETE FROM oauth_token_family WHERE family_id IN (:ids)", "ids", familyIds);
    }

    @Override
    public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) {
        return queryLimited(
            FIND_PRUNABLE_AUTH_CODE_IDS_SQL,
            new MapSqlParameterSource("cutoff", timestamps.write(cutoff)),
            limit,
            (rs, _) -> rs.getString(1)
        );
    }

    @Override
    public int deleteAuthCodesByIds(List<String> ids) {
        return deleteByIdsChunked("DELETE FROM oauth_auth_code WHERE id IN (:ids)", "ids", ids);
    }

    @Override
    public List<String> findPrunableUnusedDcrClientIds(Instant revokedBefore, int limit) {
        return queryLimited(
            FIND_PRUNABLE_UNUSED_DCR_CLIENT_IDS_SQL,
            new MapSqlParameterSource("before", timestamps.write(revokedBefore)),
            limit,
            (rs, _) -> rs.getString(1)
        );
    }

    @Override
    public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) {
        return queryLimited(
            FIND_UNUSED_DCR_CLIENT_IDS_TO_REVOKE_SQL,
            new MapSqlParameterSource()
                .addValue("before", timestamps.write(createdBefore))
                .addValue("now", timestamps.write(now)),
            limit,
            (rs, _) -> rs.getString(1)
        );
    }

    @Override
    public int deleteClientById(String clientId) {
        return jdbc.update(
            "DELETE FROM oauth_client WHERE client_id = :clientId",
            new MapSqlParameterSource("clientId", clientId)
        );
    }

    // ---- Row mappers & helpers ----

    private <T> List<T> queryLimited(String sql, MapSqlParameterSource params, int limit, RowMapper<T> mapper) {
        if (limit <= 0) {
            return List.of();
        }
        params.addValue("limit", limit);
        return List.copyOf(jdbc.query(sqlBuilder.applyLimit(sql, ":limit"), params, mapper));
    }

    private SigningKeyRow mapSigningKey(ResultSet rs) throws SQLException {
        return new SigningKeyRow(
            new OAuthKeyId(rs.getString("key_id")),
            rs.getString("public_key"),
            OAuthKeyState.valueOf(rs.getString("key_state")),
            readRequired(rs, "created_at"),
            readNullable(rs, "retire_requested_at"),
            readNullable(rs, "retired_at")
        );
    }

    private ClientRow mapClient(ResultSet rs) throws SQLException {
        List<String> uris = jsonMapper.readValue(rs.getString("redirect_uris_json"), STRING_LIST);
        return new ClientRow(
            new OAuthClientId(rs.getString("client_id")),
            rs.getString("secret_hash"),
            rs.getString("client_name"),
            List.copyOf(uris),
            OAuthRegistrationKind.valueOf(rs.getString("reg_kind")),
            OAuthClientAuthMethod.valueOf(rs.getString("auth_method")),
            readRequired(rs, "created_at"),
            rs.getString("created_by"),
            readNullable(rs, "revoked_at"),
            rs.getString("revoked_by"),
            readNullable(rs, "first_authorized_at")
        );
    }

    private AuthCodeRow mapAuthCode(ResultSet rs) throws SQLException {
        return new AuthCodeRow(
            new OAuthAuthCodeId(rs.getString("id")),
            rs.getString("handoff_hash"),
            rs.getString("code_hash"),
            new OAuthClientId(rs.getString("client_id")),
            rs.getString("owner_id"),
            rs.getString("approved_by"),
            rs.getString("redirect_uri"),
            rs.getString("client_state"),
            rs.getString("code_challenge"),
            rs.getString("resource_uri"),
            rs.getString("granted_scopes"),
            readRequired(rs, "issued_at"),
            readRequired(rs, "handoff_expires_at"),
            readNullable(rs, "handed_off_at"),
            readNullable(rs, "expires_at"),
            readNullable(rs, "consumed_at"),
            rs.getString("family_id")
        );
    }

    private TokenFamilyRow mapTokenFamily(ResultSet rs) throws SQLException {
        String reasonRaw = rs.getString("revocation_reason");
        return new TokenFamilyRow(
            new OAuthFamilyId(rs.getString("family_id")),
            new OAuthClientId(rs.getString("client_id")),
            rs.getString("owner_id"),
            rs.getString("resource_uri"),
            rs.getString("granted_scopes"),
            rs.getString("approved_by"),
            readRequired(rs, "created_at"),
            readNullable(rs, "refreshed_at"),
            readRequired(rs, "expires_at"),
            readNullable(rs, "revoked_at"),
            rs.getString("revoked_by"),
            reasonRaw == null ? null : OAuthRevocationReason.valueOf(reasonRaw)
        );
    }

    private RefreshTokenRow mapRefreshToken(ResultSet rs) throws SQLException {
        return new RefreshTokenRow(
            rs.getString("token_hash"),
            new OAuthFamilyId(rs.getString("family_id")),
            readRequired(rs, "issued_at"),
            readNullable(rs, "rotated_at")
        );
    }

    private LocalDateTime writeNullable(Instant instant) {
        return instant == null ? null : timestamps.write(instant);
    }

    private Instant readRequired(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return timestamps.read(Objects.requireNonNull(ldt, column));
    }

    private Instant readNullable(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : timestamps.read(ldt);
    }
}
