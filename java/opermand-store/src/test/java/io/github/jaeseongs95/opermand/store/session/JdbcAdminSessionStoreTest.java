package io.github.jaeseongs95.opermand.store.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.AdminSessionToken;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies {@link JdbcAdminSessionStore} persistence against V15 tables
 * ({@code admin_session_policy}, {@code admin_session_family}, {@code admin_session_token}).
 */
@VeridgerKind("INT")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcAdminSessionStoreTest {

    private static final String FAM_1 = "11111111-1111-4111-8111-111111111111";
    private static final String FAM_2 = "22222222-2222-4222-8222-222222222222";
    private static final String HASH_1 = "1".repeat(64);
    private static final String HASH_2 = "2".repeat(64);
    private static final String CFG = "a".repeat(64);
    private static final String CSRF_1 = "b".repeat(64);
    private static final String CSRF_2 = "c".repeat(64);
    private static final String CLIENT_HASH = "d".repeat(64);

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;

    JdbcAdminSessionStoreTest(JdbcClient jdbcClient, JdbcTemplate jdbc, UtcTimestamps timestamps) {
        this.jdbcClient = jdbcClient;
        this.jdbc = jdbc;
        this.timestamps = timestamps;
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM admin_session_token");
        jdbc.update("DELETE FROM admin_session_family");
        jdbc.update("DELETE FROM admin_session_policy");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0756")
    @Test
    @DisplayName("persists families and hashed tokens, enforces atomic rotation CAS, supports live listing and revocation")
    void fullSessionLifecycleAndPolicyPersistence() throws Exception {
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);
        assertThat(store.findFamily(null)).isEmpty();
        assertThat(store.findFamily(" ")).isEmpty();
        assertThat(store.findToken(null)).isEmpty();
        assertThat(store.findToken(" ")).isEmpty();
        assertThat(store.revokeFamily(null, Instant.EPOCH, AdminSessionRevocationReason.REVOKED)).isFalse();
        assertThat(store.revokeFamily(" ", Instant.EPOCH, AdminSessionRevocationReason.REVOKED)).isFalse();

        List<String> familyCols = jdbc.queryForList(
            "SELECT LOWER(COLUMN_NAME) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'ADMIN_SESSION_FAMILY' ORDER BY ORDINAL_POSITION",
            String.class
        );
        assertThat(familyCols).containsExactly(
            "family_id", "principal_subject", "auth_mode", "config_fingerprint", "csrf_token",
            "client_family", "client_hash", "created_at", "last_seen_at", "auth_time",
            "expires_at", "revoked_at", "revocation_reason"
        );

        Instant t0 = Instant.parse("2026-12-02T01:00:00Z");
        AdminSessionFamily f1 = new AdminSessionFamily(
            FAM_1, "portal-token-owner", "token", CFG, CSRF_1,
            "Chrome / Windows", CLIENT_HASH,
            t0, t0, t0, t0.plusSeconds(86400), null, null
        );
        store.insertFamily(f1);
        store.insertToken(new AdminSessionToken(HASH_1, FAM_1, t0, null));

        assertThat(store.findFamily(FAM_1)).contains(f1);
        assertThat(store.markTokenRotated(HASH_1, t0.plusSeconds(10))).isTrue();
        assertThat(store.markTokenRotated(HASH_1, t0.plusSeconds(20))).isFalse();
        assertThat(store.findToken(HASH_1).orElseThrow().rotatedAt()).isEqualTo(t0.plusSeconds(10));

        assertThat(store.touchFamily(FAM_1, t0.plusSeconds(120))).isTrue();
        assertThat(store.findFamily(FAM_1).orElseThrow().lastSeenAt()).isEqualTo(t0.plusSeconds(120));

        assertThat(store.updateAuthTime(FAM_1, t0.plusSeconds(150), t0.plusSeconds(150))).isTrue();
        assertThat(store.findFamily(FAM_1).orElseThrow().authTime()).isEqualTo(t0.plusSeconds(150));

        assertThat(store.readPolicy()).isEmpty();
        AdminSessionPolicy savedPolicy = store.savePolicy(720, "portal-token-owner", t0.plusSeconds(200));
        assertThat(savedPolicy.ttlMinutes()).isEqualTo(720);
        assertThat(store.readPolicy().orElseThrow().ttlMinutes()).isEqualTo(720);

        AdminSessionFamily f2 = new AdminSessionFamily(
            FAM_2, "portal-token-owner", "token", CFG, CSRF_2,
            "Firefox / Linux", CLIENT_HASH,
            t0, t0.plusSeconds(300), t0, t0.plusSeconds(86400), null, null
        );
        store.insertFamily(f2);
        store.insertToken(new AdminSessionToken(HASH_2, FAM_2, t0, null));

        List<AdminSessionFamily> live = store.findLiveFamilies(t0.plusSeconds(400));
        assertThat(live).extracting(AdminSessionFamily::familyId).containsExactly(FAM_2, FAM_1);

        assertThat(store.revokeFamily(FAM_1, t0.plusSeconds(500), AdminSessionRevocationReason.REVOKED)).isTrue();
        assertThat(store.revokeFamily(FAM_1, t0.plusSeconds(510), AdminSessionRevocationReason.REVOKED)).isFalse();
        assertThat(store.findFamily(FAM_1).orElseThrow().revocationReason()).isEqualTo(AdminSessionRevocationReason.REVOKED.wire());
        assertThat(store.touchFamily(FAM_1, t0.plusSeconds(520))).isFalse();
        assertThat(store.updateAuthTime(FAM_1, t0.plusSeconds(520), t0.plusSeconds(520))).isFalse();

        // Revoked and expired families must never pass markTokenRotated / touchFamily / updateAuthTime
        String hashRevokedFresh = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
        store.insertToken(new AdminSessionToken(hashRevokedFresh, FAM_1, t0.plusSeconds(505), null));
        assertThat(store.markTokenRotated(hashRevokedFresh, t0.plusSeconds(520))).isFalse();
        assertThat(store.markTokenRotated(HASH_2, t0.plusSeconds(90000))).isFalse();
        assertThat(store.touchFamily(FAM_2, t0.plusSeconds(90000))).isFalse();
        assertThat(store.updateAuthTime(FAM_2, t0.plusSeconds(90000), t0.plusSeconds(90000))).isFalse();

        // Concurrent JDBC race between revokeFamily and markTokenRotated: at most one succeeds when racing, never after revocation commits
        String famRace = "33333333-3333-4333-8333-333333333333";
        String hashRace = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
        store.insertFamily(new AdminSessionFamily(
            famRace, "portal-token-owner", "token", CFG, "e".repeat(64),
            "Chrome / Linux", CLIENT_HASH,
            t0, t0, t0, t0.plusSeconds(86400), null, null
        ));
        store.insertToken(new AdminSessionToken(hashRace, famRace, t0, null));
        java.util.concurrent.CountDownLatch raceReady = new java.util.concurrent.CountDownLatch(2);
        try (var exec = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            try {
                var revokeFuture = exec.submit(() -> {
                    raceReady.countDown();
                    raceReady.await();
                    return store.revokeFamily(famRace, t0.plusSeconds(550), AdminSessionRevocationReason.REVOKED);
                });
                var rotateFuture = exec.submit(() -> {
                    raceReady.countDown();
                    raceReady.await();
                    return store.markTokenRotated(hashRace, t0.plusSeconds(551));
                });
                boolean revokedOk = revokeFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                boolean rotatedOk = rotateFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(revokedOk).isTrue();
                if (!rotatedOk) {
                    assertThat(store.findToken(hashRace).orElseThrow().rotatedAt()).isNull();
                }
                assertThat(store.markTokenRotated(hashRace, t0.plusSeconds(552))).isFalse();
            } finally {
                exec.shutdownNow();
            }
        }
        assertThat(store.revokeAllLive(t0.plusSeconds(600), AdminSessionRevocationReason.REVOKED_ALL)).isEqualTo(1);
        assertThat(store.findLiveFamilies(t0.plusSeconds(601))).isEmpty();

        assertThat(store.pruneExpired(t0.plusSeconds(600))).isEqualTo(3);
        assertThat(store.findFamily(FAM_1)).isEmpty();
        assertThat(store.findToken(HASH_1)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0757")
    @Test
    @DisplayName("accepts every AdminSessionRevocationReason against V16 CHECK constraint and rejects unknown reasons")
    void allRevocationReasonsAcceptedAndUnknownRejected() {
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);
        Instant t0 = Instant.parse("2026-12-02T02:00:00Z");

        for (AdminSessionRevocationReason reason : AdminSessionRevocationReason.values()) {
            String famId = UUID.randomUUID().toString();
            store.insertFamily(new AdminSessionFamily(
                famId, "portal-token-owner", "token", CFG, CSRF_1,
                "Chrome / Windows", CLIENT_HASH,
                t0, t0, t0, t0.plusSeconds(86400), null, null
            ));
            assertThat(store.revokeFamily(famId, t0.plusSeconds(60), reason)).as("revoke with " + reason).isTrue();
            assertThat(store.findFamily(famId).orElseThrow().revocationReason()).isEqualTo(reason.wire());
        }

        String badFamId = UUID.randomUUID().toString();
        store.insertFamily(new AdminSessionFamily(
            badFamId, "portal-token-owner", "token", CFG, CSRF_2,
            "Chrome / Windows", CLIENT_HASH,
            t0, t0, t0, t0.plusSeconds(86400), null, null
        ));
        assertThatThrownBy(() -> jdbc.update(
            "UPDATE admin_session_family SET revoked_at = ?, revocation_reason = 'UNLISTED_REASON' WHERE family_id = ?",
            timestamps.write(t0.plusSeconds(60)),
            badFamId
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0758")
    @Test
    @DisplayName("savePolicy survives DuplicateKeyException inside an active transaction via Savepoint under PgAbortedTransactionDataSource and enforces V19 token FK")
    void savePolicyUsesSavepointInsideTransactionAndTokenForeignKeyEnforced(
        @org.springframework.beans.factory.annotation.Autowired org.springframework.transaction.PlatformTransactionManager txManager
    ) {
        org.springframework.transaction.support.TransactionTemplate tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        Instant t0 = Instant.parse("2026-12-02T03:00:00Z");

        // Pre-insert row id=1 via JdbcTemplate outside race, then force first UPDATE to affect 0 rows while INSERT hits DuplicateKeyException inside TX
        JdbcAdminSessionStore directStore = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);
        directStore.savePolicy(120, "seed-owner", t0);

        JdbcClient simulatedRaceClient = new SimulatedEmptyPolicyUpdateJdbcClient(jdbcClient);
        java.util.concurrent.atomic.AtomicInteger savepointsCreated = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger savepointsRolledBack = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger savepointsReleased = new java.util.concurrent.atomic.AtomicInteger();
        JdbcOperations countingOps = countingSavepoints(jdbc, savepointsCreated, savepointsRolledBack, savepointsReleased);
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(simulatedRaceClient, countingOps, timestamps);
        AdminSessionPolicy updated = tx.execute(_ -> {
            AdminSessionPolicy res = store.savePolicy(360, "race-winner", t0.plusSeconds(10));
            // Follow-up read/write in same TX must NOT fail with PostgreSQL 25P02 aborted transaction
            assertThat(store.readPolicy()).isPresent();
            return res;
        });
        assertThat(updated).isNotNull();
        assertThat(updated.ttlMinutes()).isEqualTo(360);
        assertThat(savepointsCreated.get()).isGreaterThanOrEqualTo(1);
        assertThat(savepointsRolledBack.get()).isGreaterThanOrEqualTo(1);
        assertThat(savepointsReleased.get()).isGreaterThanOrEqualTo(1);

        // V19 FK constraint blocks orphan admin_session_token inserts
        assertThatThrownBy(() -> jdbc.update(
            "INSERT INTO admin_session_token (token_hash, family_id, issued_at, rotated_at) VALUES (?, ?, ?, NULL)",
            "f".repeat(64), "99999999-9999-4999-8999-999999999999", timestamps.write(t0)
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0759")
    @Test
    @DisplayName("savePolicy inserts fresh row and recovers via savepoint-guarded UPDATE on concurrent insert race")
    void savePolicyViaThreeArgConstructorPersistsAndRecoversFromDuplicateKey() {
        Instant t0 = Instant.parse("2026-12-02T04:00:00Z");
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);

        AdminSessionPolicy inserted = store.savePolicy(480, "owner-a", t0);
        assertThat(inserted.ttlMinutes()).isEqualTo(480);
        assertThat(inserted.updatedBy()).isEqualTo("owner-a");
        assertThat(store.readPolicy()).contains(inserted);

        JdbcAdminSessionStore racingStore = new JdbcAdminSessionStore(new SimulatedEmptyPolicyUpdateJdbcClient(jdbcClient), jdbc, timestamps);
        AdminSessionPolicy recovered = racingStore.savePolicy(240, "owner-b", t0.plusSeconds(30));
        assertThat(recovered.ttlMinutes()).isEqualTo(240);
        assertThat(recovered.updatedBy()).isEqualTo("owner-b");
        assertThat(store.readPolicy()).contains(recovered);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0760")
    @Test
    @DisplayName("savePolicy releases savepoint on transactional insert, tolerates unsupported releaseSavepoint, and recovers outside transactions")
    void savePolicyReleasesSavepointToleratesUnsupportedReleaseAndHandlesAutoCommitRace(
        @org.springframework.beans.factory.annotation.Autowired org.springframework.transaction.PlatformTransactionManager txManager
    ) {
        org.springframework.transaction.support.TransactionTemplate tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        Instant t0 = Instant.parse("2026-12-02T05:00:00Z");

        // 1. Fresh insert inside transaction takes savepoint and releases it cleanly
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);
        AdminSessionPolicy createdInTx = tx.execute(_ -> {
            AdminSessionPolicy policy = store.savePolicy(180, "tx-owner", t0);
            assertThat(store.readPolicy()).contains(policy);
            return policy;
        });
        assertThat(createdInTx).isNotNull();
        assertThat(createdInTx.ttlMinutes()).isEqualTo(180);

        // 2. Fresh insert inside transaction when JDBC driver throws SQLFeatureNotSupportedException on releaseSavepoint
        jdbc.update("DELETE FROM admin_session_policy");
        JdbcAdminSessionStore unsupportedReleaseStore = new JdbcAdminSessionStore(jdbcClient, withUnsupportedSavepointRelease(jdbc), timestamps);
        AdminSessionPolicy createdWithUnsupportedRelease = tx.execute(_ -> unsupportedReleaseStore.savePolicy(300, "driver-compat", t0.plusSeconds(10)));
        assertThat(createdWithUnsupportedRelease).isNotNull();
        assertThat(createdWithUnsupportedRelease.ttlMinutes()).isEqualTo(300);
        assertThat(store.readPolicy()).contains(createdWithUnsupportedRelease);

        // 3. DuplicateKeyException recovery outside a transaction (autoCommit=true -> savepoint is null)
        JdbcAdminSessionStore autoCommitRaceStore = new JdbcAdminSessionStore(new SimulatedEmptyPolicyUpdateJdbcClient(jdbcClient), jdbc, timestamps);
        AdminSessionPolicy recoveredAutoCommit = autoCommitRaceStore.savePolicy(420, "autocommit-race", t0.plusSeconds(20));
        assertThat(recoveredAutoCommit.ttlMinutes()).isEqualTo(420);
        assertThat(store.readPolicy()).contains(recoveredAutoCommit);
    }

    private static JdbcOperations countingSavepoints(
        JdbcOperations delegate,
        java.util.concurrent.atomic.AtomicInteger created,
        java.util.concurrent.atomic.AtomicInteger rolledBack,
        java.util.concurrent.atomic.AtomicInteger released
    ) {
        java.util.concurrent.atomic.AtomicBoolean forceFirstUpdateZero = new java.util.concurrent.atomic.AtomicBoolean(true);
        return (JdbcOperations) java.lang.reflect.Proxy.newProxyInstance(
            JdbcOperations.class.getClassLoader(),
            new Class<?>[] {JdbcOperations.class},
            (_, method, args) -> {
                if ("execute".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof ConnectionCallback<?> callback) {
                    return delegate.execute((ConnectionCallback<Object>) conn ->
                        callback.doInConnection(countingSavepointConnection(conn, created, rolledBack, released, forceFirstUpdateZero)));
                }
                try {
                    return method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
            }
        );
    }

    private static java.sql.Connection countingSavepointConnection(
        java.sql.Connection delegate,
        java.util.concurrent.atomic.AtomicInteger created,
        java.util.concurrent.atomic.AtomicInteger rolledBack,
        java.util.concurrent.atomic.AtomicInteger released,
        java.util.concurrent.atomic.AtomicBoolean forceFirstUpdateZero
    ) {
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
            java.sql.Connection.class.getClassLoader(),
            new Class<?>[] {java.sql.Connection.class},
            (_, method, args) -> {
                if ("prepareStatement".equals(method.getName())
                    && args != null && args.length == 1 && args[0] instanceof String sql
                    && sql.contains("UPDATE admin_session_policy")
                    && forceFirstUpdateZero.compareAndSet(true, false)) {
                    java.sql.PreparedStatement ps;
                    try {
                        ps = (java.sql.PreparedStatement) method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ex) {
                        throw ex.getTargetException();
                    }
                    return java.lang.reflect.Proxy.newProxyInstance(
                        java.sql.PreparedStatement.class.getClassLoader(),
                        new Class<?>[] {java.sql.PreparedStatement.class},
                        (_, psMethod, psArgs) -> {
                            if ("executeUpdate".equals(psMethod.getName())) {
                                return 0;
                            }
                            try {
                                return psMethod.invoke(ps, psArgs);
                            } catch (java.lang.reflect.InvocationTargetException ex) {
                                throw ex.getTargetException();
                            }
                        }
                    );
                }
                switch (method.getName()) {
                    case "setSavepoint" -> created.incrementAndGet();
                    case "rollback" -> {
                        if (args != null && args.length == 1 && args[0] instanceof java.sql.Savepoint) {
                            rolledBack.incrementAndGet();
                        }
                    }
                    case "releaseSavepoint" -> released.incrementAndGet();
                    default -> {
                        // Delegate unchanged.
                    }
                }
                try {
                    return method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
            }
        );
    }

    private static JdbcOperations withUnsupportedSavepointRelease(JdbcOperations delegate) {
        return (JdbcOperations) java.lang.reflect.Proxy.newProxyInstance(
            JdbcOperations.class.getClassLoader(),
            new Class<?>[] {JdbcOperations.class},
            (_, method, args) -> {
                if ("execute".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof ConnectionCallback<?> callback) {
                    return delegate.execute((ConnectionCallback<Object>) conn -> callback.doInConnection(unsupportedSavepointReleaseConnection(conn)));
                }
                try {
                    return method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
            }
        );
    }

    private static java.sql.Connection unsupportedSavepointReleaseConnection(java.sql.Connection delegate) {
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
            java.sql.Connection.class.getClassLoader(),
            new Class<?>[] {java.sql.Connection.class},
            (_, method, args) -> {
                if ("releaseSavepoint".equals(method.getName())) {
                    throw new java.sql.SQLFeatureNotSupportedException("Simulated driver without releaseSavepoint");
                }
                try {
                    return method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
            }
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1175")
    @Test
    @DisplayName("pruneExpired removes expired-only, revoked-only, and expired+revoked families exactly once while preserving live families and keeping revoked_at leading predicate in EXPLAIN")
    void pruneExpiredCoversMutuallyExclusiveBranchesWithoutDoubleCounting() {
        JdbcAdminSessionStore store = new JdbcAdminSessionStore(jdbcClient, jdbc, timestamps);
        Instant t0 = Instant.parse("2026-12-03T00:00:00Z");
        Instant past = t0.plusSeconds(60);
        Instant cutoff = t0.plusSeconds(3600);
        Instant future = t0.plusSeconds(7200);

        String expiredOnly = UUID.randomUUID().toString();
        String revokedOnly = UUID.randomUUID().toString();
        String both = UUID.randomUUID().toString();
        String expiredRecentlyRevoked = UUID.randomUUID().toString();
        String live = UUID.randomUUID().toString();

        store.insertFamily(new AdminSessionFamily(expiredOnly, "owner", "token", CFG, CSRF_1, "Chrome", CLIENT_HASH, t0, t0, t0, past, null, null));
        store.insertToken(new AdminSessionToken("1".repeat(64), expiredOnly, t0, null));

        store.insertFamily(new AdminSessionFamily(revokedOnly, "owner", "token", CFG, CSRF_1, "Chrome", CLIENT_HASH, t0, t0, t0, future, null, null));
        store.revokeFamily(revokedOnly, past, AdminSessionRevocationReason.LOGOUT);
        store.insertToken(new AdminSessionToken("2".repeat(64), revokedOnly, t0, null));

        store.insertFamily(new AdminSessionFamily(both, "owner", "token", CFG, CSRF_1, "Chrome", CLIENT_HASH, t0, t0, t0, past, null, null));
        store.revokeFamily(both, past, AdminSessionRevocationReason.REVOKED);
        store.insertToken(new AdminSessionToken("3".repeat(64), both, t0, null));

        // Expired (expires_at <= cutoff) AND recently revoked (revoked_at > cutoff): must match InMemoryAdminSessionStore
        store.insertFamily(new AdminSessionFamily(expiredRecentlyRevoked, "owner", "token", CFG, CSRF_1, "Chrome", CLIENT_HASH, t0, t0, t0, past, null, null));
        store.revokeFamily(expiredRecentlyRevoked, future, AdminSessionRevocationReason.EXPIRED);
        store.insertToken(new AdminSessionToken("5".repeat(64), expiredRecentlyRevoked, t0, null));

        store.insertFamily(new AdminSessionFamily(live, "owner", "token", CFG, CSRF_2, "Chrome", CLIENT_HASH, t0, t0, t0, future, null, null));
        store.insertToken(new AdminSessionToken("4".repeat(64), live, t0, null));

        // Seed 250 active live rows so EXPLAIN evaluates realistic high-selectivity plans rather than tiny-table scans.
        for (int i = 0; i < 250; i++) {
            String bulkId = UUID.randomUUID().toString();
            store.insertFamily(new AdminSessionFamily(bulkId, "owner", "token", CFG, CSRF_2, "Chrome", CLIENT_HASH, t0, t0, t0, future, null, null));
        }

        org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate named =
            new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc);
        for (String sql : List.of(
            JdbcAdminSessionStore.PRUNE_EXPIRED_FAMILIES_SQL,
            JdbcAdminSessionStore.PRUNE_REVOKED_FAMILIES_SQL,
            JdbcAdminSessionStore.PRUNE_EXPIRED_RECENTLY_REVOKED_FAMILIES_SQL
        )) {
            String plan = String.join("\n", named.queryForList("EXPLAIN " + sql, java.util.Map.of("cutoff", timestamps.write(cutoff)), String.class));
            assertThat(plan).as("EXPLAIN for %s", sql)
                .doesNotContain("tableScan")
                .containsIgnoringCase("IX_ADMIN_SESS_FAM_REV_EXP");
        }

        assertThat(store.pruneExpired(cutoff)).isEqualTo(4);
        assertThat(store.findFamily(expiredOnly)).isEmpty();
        assertThat(store.findFamily(revokedOnly)).isEmpty();
        assertThat(store.findFamily(both)).isEmpty();
        assertThat(store.findFamily(expiredRecentlyRevoked)).isEmpty();
        assertThat(store.findToken("5".repeat(64))).isEmpty();
        assertThat(store.findFamily(live)).isPresent();
        assertThat(store.findToken("4".repeat(64))).isPresent();
    }

    private static final class SimulatedEmptyPolicyUpdateJdbcClient implements JdbcClient {
        private final JdbcClient delegate;
        private int updatePolicyCalls;

        private SimulatedEmptyPolicyUpdateJdbcClient(JdbcClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public @NonNull StatementSpec sql(@NonNull String sql) {
            StatementSpec inner = delegate.sql(sql);
            boolean firstPolicyUpdate = sql.contains("UPDATE admin_session_policy") && updatePolicyCalls++ == 0;
            if (!firstPolicyUpdate) {
                return inner;
            }
            return wrapZeroUpdateStatementSpec(inner);
        }

        private static StatementSpec wrapZeroUpdateStatementSpec(StatementSpec inner) {
            return (StatementSpec) java.lang.reflect.Proxy.newProxyInstance(
                StatementSpec.class.getClassLoader(),
                new Class<?>[] {StatementSpec.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName())) {
                        return 0;
                    }
                    try {
                        Object res = method.invoke(inner, args);
                        return res == inner ? proxy : res;
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getTargetException();
                    }
                }
            );
        }
    }
}
