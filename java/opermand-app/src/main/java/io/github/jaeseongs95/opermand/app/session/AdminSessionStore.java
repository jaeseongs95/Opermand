package io.github.jaeseongs95.opermand.app.session;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for token-theft-resilient administrator browser sessions, atomic single-use rotation,
 * family revocation, and configurable session expiration policy.
 */
public interface AdminSessionStore {

    Optional<AdminSessionPolicy> readPolicy();

    AdminSessionPolicy savePolicy(int ttlMinutes, String updatedBy, Instant updatedAt);

    void insertFamily(AdminSessionFamily family);

    void insertToken(AdminSessionToken token);

    Optional<AdminSessionFamily> findFamily(String familyId);

    Optional<AdminSessionToken> findToken(String tokenHash);

    boolean markTokenRotated(String tokenHash, Instant rotatedAt);

    boolean touchFamily(String familyId, Instant lastSeenAt);

    boolean updateAuthTime(String familyId, Instant authTime, Instant lastSeenAt);

    boolean revokeFamily(String familyId, Instant revokedAt, AdminSessionRevocationReason reason);

    int revokeAllLive(Instant revokedAt, AdminSessionRevocationReason reason);

    List<AdminSessionFamily> findLiveFamilies(Instant now);

    int pruneExpired(Instant cutoff);
}
