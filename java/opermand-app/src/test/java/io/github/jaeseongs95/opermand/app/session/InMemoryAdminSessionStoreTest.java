package io.github.jaeseongs95.opermand.app.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class InMemoryAdminSessionStoreTest {

    private static final Instant T0 = Instant.parse("2026-12-02T00:00:00Z");
    private static final String HEX_A = "a".repeat(64);
    private static final String HEX_B = "b".repeat(64);
    private static final String HEX_C = "c".repeat(64);

    private static AdminSessionFamily sampleFamily(String familyId, Instant lastSeenAt, Instant expiresAt) {
        return new AdminSessionFamily(
            familyId,
            "owner",
            "token",
            HEX_A,
            HEX_B,
            "Chrome / Windows",
            HEX_C,
            T0,
            lastSeenAt,
            T0,
            expiresAt,
            null,
            null
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4110")
    @Test
    @DisplayName("Validates policy TTL/timeout bounds, family invariants, and token CAS/pruning lifecycle")
    void exercisesPolicyFamilyAndInMemoryStoreContracts() {
        assertThatThrownBy(() -> new AdminSessionPolicy(14, "owner", T0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionPolicy(43_201, "owner", T0)).isInstanceOf(IllegalArgumentException.class);
        AdminSessionPolicy pMin = new AdminSessionPolicy(15, "owner", T0);
        assertThat(pMin.ttlSeconds()).isEqualTo(900L);
        assertThatThrownBy(() -> AdminSessionPolicy.validateTimeouts(899L, 900L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminSessionPolicy.validateTimeouts(900L, 43_200L * 60L + 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminSessionPolicy.validateTimeouts(1800L, 900L)).isInstanceOf(IllegalArgumentException.class);
        AdminSessionPolicy.validateTimeouts(900L, 1800L);

        assertThatThrownBy(() -> sampleFamily(" ", T0, T0.plusSeconds(900))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sampleFamily("x".repeat(37), T0, T0.plusSeconds(900))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "password", HEX_A, HEX_B, "Chrome", HEX_C, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", null, HEX_B, "Chrome", HEX_C, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", "bad-hex", HEX_B, "Chrome", HEX_C, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", HEX_A, null, "Chrome", HEX_C, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", HEX_A, "bad-csrf", "Chrome", HEX_C, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", HEX_A, HEX_B, "Chrome", null, T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionFamily(
            "fam-1", "owner", "token", HEX_A, HEX_B, "Chrome", "bad-client", T0, T0, T0, T0.plusSeconds(900), null, null
        )).isInstanceOf(IllegalArgumentException.class);

        AdminSessionFamily shortFam = sampleFamily("short", T0, T0.plusSeconds(3600));
        assertThat(shortFam.shortId()).isEqualTo("short");
        assertThat(shortFam.effectiveExpiresAt(15)).isEqualTo(T0.plusSeconds(900));

        assertThatThrownBy(() -> new AdminSessionToken(null, "fam-1", T0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionToken("bad", "fam-1", T0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionToken(HEX_A, " ", T0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminSessionToken(HEX_A, "x".repeat(37), T0, null)).isInstanceOf(IllegalArgumentException.class);

        InMemoryAdminSessionStore store = new InMemoryAdminSessionStore();
        assertThat(store.readPolicy()).isEmpty();
        assertThat(store.savePolicy(60, "owner", T0).ttlMinutes()).isEqualTo(60);
        assertThat(store.readPolicy()).isPresent();

        assertThat(store.findFamily(null)).isEmpty();
        assertThat(store.findFamily(" ")).isEmpty();
        assertThat(store.findToken(null)).isEmpty();
        assertThat(store.findToken(" ")).isEmpty();
        assertThat(store.revokeFamily(" ", T0, AdminSessionRevocationReason.LOGOUT)).isFalse();
        assertThat(store.revokeFamily("missing", T0, AdminSessionRevocationReason.LOGOUT)).isFalse();

        AdminSessionFamily liveOld = sampleFamily("11111111-1111-1111-1111-111111111111", T0.plusSeconds(10), T0.plus(Duration.ofHours(2)));
        AdminSessionFamily liveNew = sampleFamily("22222222-2222-2222-2222-222222222222", T0.plusSeconds(20), T0.plus(Duration.ofHours(2)));
        AdminSessionFamily expired = sampleFamily("33333333-3333-3333-3333-333333333333", T0, T0.plusSeconds(30));
        store.insertFamily(liveOld);
        store.insertFamily(liveNew);
        store.insertFamily(expired);
        store.insertToken(new AdminSessionToken(HEX_A, liveOld.familyId(), T0, null));
        store.insertToken(new AdminSessionToken(HEX_B, expired.familyId(), T0, null));

        assertThat(store.markTokenRotated(HEX_A, T0.plusSeconds(5))).isTrue();
        assertThat(store.markTokenRotated(HEX_A, T0.plusSeconds(6))).isFalse();
        assertThat(store.markTokenRotated(HEX_B, T0.plusSeconds(31))).isFalse();

        assertThat(store.touchFamily(liveOld.familyId(), T0.plusSeconds(50))).isTrue();
        assertThat(store.updateAuthTime(liveOld.familyId(), T0.plusSeconds(50), T0.plusSeconds(55))).isTrue();
        assertThat(store.touchFamily(expired.familyId(), T0.plusSeconds(31))).isFalse();
        assertThat(store.updateAuthTime(expired.familyId(), T0.plusSeconds(31), T0.plusSeconds(31))).isFalse();
        assertThat(store.findFamily(liveOld.familyId())).get().satisfies(f -> {
            assertThat(f.authTime()).isEqualTo(T0.plusSeconds(50));
            assertThat(f.lastSeenAt()).isEqualTo(T0.plusSeconds(55));
        });

        List<AdminSessionFamily> live = store.findLiveFamilies(T0.plusSeconds(60));
        assertThat(live).extracting(AdminSessionFamily::familyId).containsExactly(liveOld.familyId(), liveNew.familyId());

        assertThat(store.revokeFamily(liveNew.familyId(), T0.plusSeconds(70), AdminSessionRevocationReason.REVOKED)).isTrue();
        assertThat(store.revokeFamily(liveNew.familyId(), T0.plusSeconds(71), AdminSessionRevocationReason.REVOKED)).isFalse();
        assertThat(store.touchFamily(liveNew.familyId(), T0.plusSeconds(80))).isFalse();
        assertThatThrownBy(() -> store.touchFamily(null, T0.plusSeconds(80))).isInstanceOf(NullPointerException.class);
        assertThat(store.touchFamily("missing", T0.plusSeconds(80))).isFalse();
        assertThat(store.updateAuthTime(liveNew.familyId(), T0.plusSeconds(80), T0.plusSeconds(80))).isFalse();
        assertThatThrownBy(() -> store.updateAuthTime(null, T0.plusSeconds(80), T0.plusSeconds(80))).isInstanceOf(NullPointerException.class);
        assertThat(store.updateAuthTime("missing", T0.plusSeconds(80), T0.plusSeconds(80))).isFalse();
        assertThat(store.findFamily(liveNew.familyId())).get().satisfies(f -> assertThat(f.lastSeenAt()).isEqualTo(T0.plusSeconds(20)));

        // pruneExpired removes expired & revoked families and their orphaned tokens while keeping liveOld
        int pruned = store.pruneExpired(T0.plusSeconds(90));
        assertThat(pruned).isEqualTo(2);
        assertThat(store.findToken(HEX_B)).isEmpty();
        assertThat(store.findToken(HEX_A)).isPresent();
        assertThat(store.revokeAllLive(T0.plusSeconds(100), AdminSessionRevocationReason.REVOKED_ALL)).isEqualTo(1);
        assertThat(store.revokeAllLive(T0.plusSeconds(101), AdminSessionRevocationReason.REVOKED_ALL)).isZero();
    }
}
