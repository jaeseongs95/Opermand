package io.github.jaeseongs95.opermand.app.oauth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;

/**
 * Storage port for OAuth 2.1 signing keys, clients, authorization codes/handoffs, token families, and refresh tokens.
 * Transaction boundaries and savepoints are owned by {@code opermand-app} services ({@code A-TX-BOUNDARY}).
 */
public interface OAuthRepository {

    // ---- Signing keys ----

    List<SigningKeyRow> listSigningKeys();

    Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId);

    void insertSigningKey(SigningKeyRow row);

    int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt);

    int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt);

    int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt);

    List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant retireRequestedBefore, int limit);

    // ---- Clients ----

    List<ClientRow> listClients();

    Optional<ClientRow> findClient(OAuthClientId clientId);

    long countActiveDcrClients();

    void insertClient(ClientRow row);

    int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris);

    int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy);

    // ---- Authorization codes / handoffs ----

    long countPendingHandoffs(Instant now);

    /** Unconsumed, unexpired handoffs of one client (ADR-0014 per-client pending consent cap). */
    long countPendingHandoffsByClient(OAuthClientId clientId, Instant now);

    void insertHandoff(AuthCodeRow row);

    Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash);

    boolean existsUnconsumedHandoff(String handoffHash, Instant now);

    Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash);

    Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id);

    /** CAS 1: atomically consume browser handoff and issue short-lived authorization code (affectedRows == 1). */
    int consumeHandoffAndIssueCode(
        String handoffHash,
        Instant now,
        String codeHash,
        String ownerId,
        String approvedBy,
        Instant codeExpiresAt
    );

    /** CAS 1 (deny): atomically consume browser handoff without issuing a code. */
    int consumeHandoffDenied(String handoffHash, Instant now, String deniedBy);

    /** Consumes every live pending consent as denied (ADR-0013 8, "clear pending consents"). */
    int denyAllPendingHandoffs(Instant now, String deniedBy);

    /** CAS 2: atomically consume authorization code and bind it to the created token family (affectedRows == 1). */
    int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId familyId);

    // ---- Token families & refresh tokens ----

    void insertTokenFamily(TokenFamilyRow row);

    Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId);

    boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now);

    List<TokenFamilyRow> listActiveTokenFamilies(Instant now);

    int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt);

    int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason);

    int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason);

    /** Revokes every token family that is not revoked yet (ADR-0013 7, "disconnect everything"). */
    int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason);

    void insertRefreshToken(RefreshTokenRow row);

    Optional<RefreshTokenRow> findRefreshToken(String tokenHash);

    /** CAS 3: atomically rotate an unrotated refresh token belonging to an active, non-expired family. */
    int rotateRefreshTokenIfActive(String tokenHash, Instant now);

    // ---- Pruner batch selectors & deleters (ORDER BY <pk> + SqlBuilder.generateLimit(":limit")) ----

    List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit);

    int deleteRefreshTokensByHashes(List<String> hashes);

    List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit);

    int deleteTokenFamiliesByIds(List<String> familyIds);

    List<String> findPrunableAuthCodeIds(Instant cutoff, int limit);

    int deleteAuthCodesByIds(List<String> ids);

    List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit);

    /**
     * Live DCR clients created at or before {@code createdBefore} that were never approved (no handed-off code, no token
     * family) and have no pending handoff that is still open at {@code now} (ADR-0014 6d).
     */
    List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit);

    int deleteClientById(String clientId);
}
