package io.github.jaeseongs95.opermand.app.session;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe in-memory {@link AdminSessionStore} fallback used in isolated tests without JDBC.
 */
public final class InMemoryAdminSessionStore implements AdminSessionStore {

    private final ConcurrentHashMap<String, AdminSessionFamily> families = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AdminSessionToken> tokens = new ConcurrentHashMap<>();
    private final AtomicReference<AdminSessionPolicy> policy = new AtomicReference<>();

    @Override
    public Optional<AdminSessionPolicy> readPolicy() {
        return Optional.ofNullable(policy.get());
    }

    @Override
    public AdminSessionPolicy savePolicy(int ttlMinutes, String updatedBy, Instant updatedAt) {
        AdminSessionPolicy next = new AdminSessionPolicy(ttlMinutes, updatedBy, updatedAt);
        policy.set(next);
        return next;
    }

    @Override
    public void insertFamily(AdminSessionFamily family) {
        Objects.requireNonNull(family, "family");
        families.put(family.familyId(), family);
    }

    @Override
    public void insertToken(AdminSessionToken token) {
        Objects.requireNonNull(token, "token");
        tokens.put(token.tokenHash(), token);
    }

    @Override
    public Optional<AdminSessionFamily> findFamily(String familyId) {
        if (familyId == null || familyId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(families.get(familyId));
    }

    @Override
    public Optional<AdminSessionToken> findToken(String tokenHash) {
        if (tokenHash == null || tokenHash.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(tokens.get(tokenHash));
    }

    @Override
    public boolean markTokenRotated(String tokenHash, Instant rotatedAt) {
        Objects.requireNonNull(tokenHash, "tokenHash");
        Objects.requireNonNull(rotatedAt, "rotatedAt");
        AtomicBoolean swapped = new AtomicBoolean(false);
        tokens.computeIfPresent(tokenHash, (k, existing) -> {
            if (existing.rotatedAt() != null) {
                return existing;
            }
            AdminSessionFamily family = families.get(existing.familyId());
            if (family == null || family.isRevoked() || !family.expiresAt().isAfter(rotatedAt)) {
                return existing;
            }
            swapped.set(true);
            return existing.withRotatedAt(rotatedAt);
        });
        return swapped.get();
    }

    @Override
    public boolean touchFamily(String familyId, Instant lastSeenAt) {
        Objects.requireNonNull(familyId, "familyId");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        AtomicBoolean updated = new AtomicBoolean(false);
        families.computeIfPresent(familyId, (k, existing) -> {
            if (existing.isRevoked() || !existing.expiresAt().isAfter(lastSeenAt)) {
                return existing;
            }
            updated.set(true);
            return existing.withLastSeenAt(lastSeenAt);
        });
        return updated.get();
    }

    @Override
    public boolean updateAuthTime(String familyId, Instant authTime, Instant lastSeenAt) {
        Objects.requireNonNull(familyId, "familyId");
        Objects.requireNonNull(authTime, "authTime");
        Objects.requireNonNull(lastSeenAt, "lastSeenAt");
        AtomicBoolean updated = new AtomicBoolean(false);
        families.computeIfPresent(familyId, (k, existing) -> {
            if (existing.isRevoked() || !existing.expiresAt().isAfter(lastSeenAt)) {
                return existing;
            }
            updated.set(true);
            return existing.withAuthTime(authTime, lastSeenAt);
        });
        return updated.get();
    }

    @Override
    public boolean revokeFamily(String familyId, Instant revokedAt, AdminSessionRevocationReason reason) {
        if (familyId == null || familyId.isBlank()) {
            return false;
        }
        Objects.requireNonNull(revokedAt, "revokedAt");
        Objects.requireNonNull(reason, "reason");
        AtomicBoolean changed = new AtomicBoolean(false);
        families.computeIfPresent(familyId, (k, existing) -> {
            if (existing.isRevoked()) {
                return existing;
            }
            changed.set(true);
            return existing.withRevoked(revokedAt, reason.wire());
        });
        return changed.get();
    }

    @Override
    public int revokeAllLive(Instant revokedAt, AdminSessionRevocationReason reason) {
        Objects.requireNonNull(revokedAt, "revokedAt");
        Objects.requireNonNull(reason, "reason");
        int count = 0;
        for (String id : families.keySet()) {
            AdminSessionFamily fam = families.get(id);
            if (fam != null && !fam.isRevoked() && fam.expiresAt().isAfter(revokedAt)) {
                if (revokeFamily(id, revokedAt, reason)) {
                    count++;
                }
            }
        }
        return count;
    }

    @Override
    public List<AdminSessionFamily> findLiveFamilies(Instant now) {
        Objects.requireNonNull(now, "now");
        return families.values().stream()
            .filter(f -> !f.isRevoked() && f.expiresAt().isAfter(now))
            .sorted(Comparator.comparing(AdminSessionFamily::lastSeenAt).reversed()
                .thenComparing(Comparator.comparing(AdminSessionFamily::familyId).reversed()))
            .toList();
    }

    @Override
    public int pruneExpired(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        int removed = 0;
        for (AdminSessionFamily fam : families.values()) {
            if (!fam.expiresAt().isAfter(cutoff) || (fam.revokedAt() != null && !fam.revokedAt().isAfter(cutoff))) {
                if (families.remove(fam.familyId(), fam)) {
                    removed++;
                }
            }
        }
        for (AdminSessionToken tok : tokens.values()) {
            if (!families.containsKey(tok.familyId())) {
                tokens.remove(tok.tokenHash(), tok);
            }
        }
        return removed;
    }
}
