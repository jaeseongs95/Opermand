package io.github.jaeseongs95.opermand.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * S4-SE-06, S4-SE-11, S4-SE-15, S4-SE-16, B-2b: deterministic unit tests on injected {@link Clock} for
 * {@link LoginThrottle}, {@link PreAuthSessionGuard}, {@link BrowserSessionAdapter}, {@link OwnerSubjectPolicy},
 * {@link SourceAddressKey}, and {@link UiTicketSigner}.
 */
class SecurityUnitsTest {

    @Test
    @DisplayName("S4-SE-15: LoginThrottle blocks on 5th failure, doubles Retry-After up to 15m, and resets on success")
    void loginThrottleDoublesBackoffAndResetsOnSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T00:00:00Z"));
        LoginThrottle throttle = new LoginThrottle(clock);
        SourceAddressKey src = SourceAddressKey.fromRemoteAddr("2001:db8:abcd:0012:1111:2222:3333:4444");
        assertThat(src.value()).isEqualTo(SourceAddressKey.fromRemoteAddr("2001:db8:abcd:0012:aaaa:bbbb:cccc:dddd").value());

        for (int i = 1; i <= 4; i++) {
            assertThat(throttle.recordFailure(src)).isZero();
            assertThat(throttle.checkRetryAfterSeconds(src)).isZero();
        }
        long fifth = throttle.recordFailure(src);
        assertThat(fifth).isEqualTo(15L);
        assertThat(throttle.checkRetryAfterSeconds(src)).isPositive();

        long sixth = throttle.recordFailure(src);
        assertThat(sixth).isEqualTo(30L);

        long capped = 0L;
        for (int i = 0; i < 12; i++) {
            capped = throttle.recordFailure(src);
        }
        assertThat(capped).isEqualTo(900L);

        throttle.recordSuccess(src);
        assertThat(throttle.checkRetryAfterSeconds(src)).isZero();
    }

    @Test
    @DisplayName("S4-SE-16: PreAuthSessionGuard caps pre-auth sessions at 256 with 5m timeout and frees slots on promotion or destruction")
    void preAuthSessionGuardCapsAt256AndFreesOnPromote() {
        PreAuthSessionGuard guard = new PreAuthSessionGuard();
        List<MockHttpSession> sessions = new ArrayList<>();
        for (int i = 0; i < PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS; i++) {
            MockHttpSession s = new MockHttpSession();
            assertThat(guard.registerPreAuthSession(s)).isTrue();
            assertThat(s.getMaxInactiveInterval()).isEqualTo(PreAuthSessionGuard.PRE_AUTH_MAX_INACTIVE_SECONDS);
            sessions.add(s);
        }
        assertThat(guard.isSaturated()).isTrue();
        assertThat(guard.registerPreAuthSession(new MockHttpSession())).isFalse();

        MockHttpSession promoted = sessions.get(0);
        guard.promoteToAuthenticated(promoted, promoted.getId());
        assertThat(promoted.getMaxInactiveInterval()).isEqualTo(PreAuthSessionGuard.AUTHENTICATED_MAX_INACTIVE_SECONDS);
        assertThat(guard.activePreAuthCount()).isEqualTo(PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS - 1);
        assertThat(guard.isSaturated()).isFalse();

        guard.release(sessions.get(1).getId());
        assertThat(guard.activePreAuthCount()).isEqualTo(PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS - 2);
    }

    @Test
    @DisplayName("S4-SE-11: BrowserSessionAdapter enforces 30m idle timeout and 12h absolute lifetime")
    void browserSessionExpiresOnIdleAndAbsoluteLimit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T00:00:00Z"));
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(clock);

        MockHttpSession idleSession = new MockHttpSession();
        adapter.markAuthenticated(idleSession);
        clock.advance(Duration.ofMinutes(29));
        assertThat(adapter.isExpired(idleSession)).isFalse();
        clock.advance(Duration.ofMinutes(30));
        assertThat(adapter.isExpired(idleSession)).isTrue();

        MockHttpSession longSession = new MockHttpSession();
        adapter.markAuthenticated(longSession);
        for (int i = 0; i < 24; i++) {
            clock.advance(Duration.ofMinutes(29));
            assertThat(adapter.isExpired(longSession)).isFalse();
        }
        clock.advance(Duration.ofMinutes(25));
        assertThat(adapter.isExpired(longSession)).isTrue();
    }

    @Test
    @DisplayName("S4-SE-06: OwnerSubjectPolicy enforces exact issuer and subject and rejects multi-account OIDC configuration")
    void ownerSubjectPolicyEnforcesSingleIssuerAndSubject() {
        WebSecuritySettings oidc = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://admin.example",
            "https://idp.example/", "client-1", SecretValue.of("secret-1"), "owner-sub-1",
            null, "", "", false
        );
        OwnerSubjectPolicy policy = new OwnerSubjectPolicy(oidc);
        assertThat(policy.isAllowedOwner("https://idp.example", "owner-sub-1")).isTrue();
        assertThat(policy.isAllowedOwner("https://idp.example/", "owner-sub-1")).isTrue();
        assertThat(policy.isAllowedOwner("https://other-idp.example", "owner-sub-1")).isFalse();
        assertThat(policy.isAllowedOwner("https://idp.example", "other-sub")).isFalse();

        WebSecuritySettings multi = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://admin.example",
            "https://idp.example", "client-1", SecretValue.of("secret-1"), "a,b",
            null, "", "", false
        );
        assertThatThrownBy(() -> new OwnerSubjectPolicy(multi)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("B-2b / S4-AD-11: UiTicketSigner enforces one-time GET claim, non-consuming HEAD, target binding, and 10m TTL cap")
    void uiTicketSignerEnforcesOneTimeAndBinding() {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T00:00:00Z"));
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "https://admin.example",
            "", "", null, "", SecretValue.of("ticket-signing-secret-key"), "", "", false
        );
        UiTicketSigner signer = new UiTicketSigner(settings, clock);

        String ticket = signer.signDownloadTicket("a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), clock.instant().plusSeconds(3600));
        // HEAD does not consume
        assertThat(signer.verifyDownloadTicket(ticket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isTrue();
        // Wrong target rejected
        assertThat(signer.verifyDownloadTicket(ticket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "other", "d".repeat(64), false)).isFalse();
        // First GET succeeds and consumes
        assertThat(signer.verifyDownloadTicket(ticket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), true)).isTrue();
        // Second GET is rejected
        assertThat(signer.verifyDownloadTicket(ticket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), true)).isFalse();

        // Expiry capped at 10m
        String expiring = signer.signDownloadTicket("a".repeat(48), "b".repeat(64), "e".repeat(32), "prod", "d".repeat(64), clock.instant().plusSeconds(3600));
        clock.advance(Duration.ofMinutes(11));
        assertThat(signer.verifyDownloadTicket(expiring, "a".repeat(48), "b".repeat(64), "e".repeat(32), "prod", "d".repeat(64), false)).isFalse();

        String card = signer.signCardTicket("approval", "op-1", Duration.ofMinutes(5));
        assertThat(signer.verifyCardTicket(card, "approval", "op-1")).isTrue();
        assertThat(signer.verifyCardTicket(card, "approval", "op-2")).isFalse();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
