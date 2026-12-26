package io.github.jaeseongs95.opermand.store.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies {@link JdbcDeviceTokenStore} persists only the SHA-256 digest (no raw secret column),
 * supports idempotent append-only revocation, and projects summaries without digests.
 */
@VeridgerKind("SEC")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcDeviceTokenStoreTest {

    private static final String DIGEST_A = "a".repeat(64);
    private static final String DIGEST_B = "b".repeat(64);

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;

    JdbcDeviceTokenStoreTest(JdbcClient jdbcClient, JdbcTemplate jdbc, UtcTimestamps timestamps) {
        this.jdbcClient = jdbcClient;
        this.jdbc = jdbc;
        this.timestamps = timestamps;
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM device_token_revocation");
        jdbc.update("DELETE FROM device_token");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0539")
    @Test
    @DisplayName("stores only SHA-256 hex digest, lists summaries in order, and revokes idempotently without UPDATE/DELETE")
    void storesDigestOnlyAndRevokesIdempotently() {
        JdbcDeviceTokenStore store = new JdbcDeviceTokenStore(jdbcClient, jdbc, timestamps);

        List<String> columns = jdbc.queryForList(
            "SELECT LOWER(COLUMN_NAME) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'DEVICE_TOKEN' ORDER BY ORDINAL_POSITION",
            String.class
        );
        assertThat(columns).containsExactly("id", "name", "secret_sha256", "created_at", "created_by");

        DeviceTokenId id1 = new DeviceTokenId("ABCDEFGHIJKLMNOPQRSTUV");
        DeviceTokenId id2 = new DeviceTokenId("abcdefghijklmnopqrstuv");
        Instant t1 = Instant.parse("2026-11-30T01:00:00Z");
        Instant t2 = Instant.parse("2026-11-30T02:00:00Z");
        Instant revokeAt = Instant.parse("2026-11-30T03:00:00Z");

        store.insert(new DeviceToken(id1, "workstation-1", new DeviceTokenSecretDigest(DIGEST_A), t1, "owner", null, null));
        store.insert(new DeviceToken(id2, "laptop-2", new DeviceTokenSecretDigest(DIGEST_B), t2, "owner", null, null));

        DeviceToken loaded = store.findById(id1).orElseThrow();
        assertThat(loaded.name()).isEqualTo("workstation-1");
        assertThat(loaded.secretSha256().hex()).isEqualTo(DIGEST_A);
        assertThat(loaded.isRevoked()).isFalse();
        assertThat(loaded.secretSha256().toString()).doesNotContain(DIGEST_A);

        assertThat(store.appendRevocationIfAbsent(id1, revokeAt, "owner")).isTrue();
        assertThat(store.appendRevocationIfAbsent(id1, revokeAt.plusSeconds(60), "owner")).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM device_token_revocation WHERE token_id = ?", Integer.class, id1.value())).isEqualTo(1);

        DeviceToken revoked = store.findById(id1).orElseThrow();
        assertThat(revoked.isRevoked()).isTrue();
        assertThat(revoked.revokedAt()).isEqualTo(revokeAt);
        assertThat(revoked.revokedBy()).isEqualTo("owner");

        List<DeviceTokenSummary> summaries = store.listAll();
        assertThat(summaries).hasSize(2);
        assertThat(summaries.get(0).id()).isEqualTo(id1);
        assertThat(summaries.get(0).isRevoked()).isTrue();
        assertThat(summaries.get(1).id()).isEqualTo(id2);
        assertThat(summaries.get(1).isRevoked()).isFalse();

        assertThat(store.findById(new DeviceTokenId("0123456789ABCDEFabcdef"))).isEmpty();
        assertThatThrownBy(() -> new DeviceTokenId("too-short")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceTokenSecretDigest("not-hex")).isInstanceOf(IllegalArgumentException.class);
    }
}
