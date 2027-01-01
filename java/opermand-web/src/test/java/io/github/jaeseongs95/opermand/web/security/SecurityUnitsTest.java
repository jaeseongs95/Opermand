package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

/**
 * Deterministic unit tests on injected {@link Clock} for
 * {@link LoginThrottle}, {@link PreAuthSessionGuard}, {@link BrowserSessionAdapter}, {@link OwnerSubjectPolicy},
 * {@link SourceAddressKey}, and {@link UiTicketSigner}.
 */
@VeridgerKind("SEC")
class SecurityUnitsTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0336")
    @Test
    @DisplayName("LoginThrottle blocks on 5th failure, doubles Retry-After up to 15m, and resets on success")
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

        for (int i = 0; i < 10_000; i++) {
            int thirdOctet = (i / 250) & 0xFF;
            int fourthOctet = (i % 250) + 1;
            throttle.recordFailure(SourceAddressKey.fromRemoteAddr("198.51." + thirdOctet + "." + fourthOctet));
        }
        assertThat(throttle.trackedSourceCount()).isLessThanOrEqualTo(LoginThrottle.MAX_TRACKED_SOURCES);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0337")
    @Test
    @DisplayName("PreAuthSessionGuard caps pre-auth sessions at 256 with 5m timeout and frees slots on promotion or destruction")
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

        MockHttpSession promoted = sessions.getFirst();
        guard.promoteToAuthenticated(promoted, promoted.getId());
        assertThat(promoted.getMaxInactiveInterval()).isEqualTo(PreAuthSessionGuard.AUTHENTICATED_MAX_INACTIVE_SECONDS);
        assertThat(guard.activePreAuthCount()).isEqualTo(PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS - 1);
        assertThat(guard.isSaturated()).isFalse();

        guard.release(sessions.get(1).getId());
        assertThat(guard.activePreAuthCount()).isEqualTo(PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS - 2);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0338")
    @Test
    @DisplayName("BrowserSessionAdapter enforces 30m idle timeout and 12h absolute lifetime")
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0339")
    @Test
    @DisplayName("OwnerSubjectPolicy enforces exact issuer and subject and rejects multi-account OIDC configuration")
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0340")
    @Test
    @DisplayName("B-2b / UiTicketSigner enforces one-time GET claim, non-consuming HEAD, target binding, and 10m TTL cap")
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

        String card = signer.signCardTicket(CardTicketScope.APPROVAL_DECIDE, "op-1", Duration.ofMinutes(5));
        assertThat(signer.verifyCardTicket(card, CardTicketScope.APPROVAL_DECIDE, "op-1")).isTrue();
        assertThat(signer.verifyCardTicket(card, CardTicketScope.APPROVAL_DECIDE, "op-2")).isFalse();
        assertThat(signer.verifyCardTicket(card, CardTicketScope.APPROVAL_OUTPUT, "op-1")).isFalse();

        // Fast format pre-validation: rejects wrong signature lengths, non-base64url chars, and out-of-range epoch seconds
        long futureExp = clock.instant().plusSeconds(120).getEpochSecond();
        assertThat(signer.isValidUnexpiredDownloadTicketFormat(futureExp + ".short")).isFalse();
        assertThat(signer.isValidUnexpiredDownloadTicketFormat(futureExp + "." + "A".repeat(42) + "+")).isFalse();
        assertThat(signer.isValidUnexpiredDownloadTicketFormat(futureExp + "." + "A".repeat(42) + "/")).isFalse();
        assertThat(signer.isValidUnexpiredDownloadTicketFormat(futureExp + "." + "Az09-_".repeat(7) + "X")).isTrue();

        assertThat(signer.isValidUnexpiredDownloadTicketFormat("+" + expiring)).isFalse();
        assertThat(signer.verifyDownloadTicket("+" + ticket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();

        for (String overflowTicket : List.of("999999999999999999." + "A".repeat(43), "-999999999999999999." + "A".repeat(43), "+" + futureExp + "." + "A".repeat(43))) {
            assertThat(signer.isValidUnexpiredDownloadTicketFormat(overflowTicket)).isFalse();
            assertThat(signer.verifyDownloadTicket(overflowTicket, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
            assertThat(signer.verifyCardTicket(overflowTicket, CardTicketScope.APPROVAL_DECIDE, "op-1")).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0341")
    @Test
    @DisplayName("SourceAddressKey ignores forwarding headers by default, resolves loopback proxy headers rightmost-first when opted in, and normalizes IPv6/zones")
    void sourceAddressKeyNormalizesAndResolvesForwardedHeadersSafely() {
        assertThatThrownBy(() -> new SourceAddressKey(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceAddressKey("a".repeat(65))).isInstanceOf(IllegalArgumentException.class);

        assertThat(SourceAddressKey.fromRequest(null).value()).isEqualTo("unknown");
        assertThat(SourceAddressKey.fromRequest(null, true).value()).isEqualTo("unknown");
        assertThat(SourceAddressKey.fromRemoteAddr("").value()).isEqualTo("unknown");
        assertThat(SourceAddressKey.fromRemoteAddr("non-ip-peer").value()).isEqualTo("non-ip-peer");
        assertThat(SourceAddressKey.fromRemoteAddr("fe80::1ff:fe23:4567:890a%eth0").value()).isEqualTo("fe80:0:0:0:0:0:0:0/64");
        assertThat(SourceAddressKey.fromRemoteAddr("h".repeat(80)).value()).hasSize(64);
        assertThat(SourceAddressKey.fromRemoteAddr("198.51.100.7").scoped("bearer").value()).isEqualTo("bearer:198.51.100.7");

        // By default, when trustProxyHeaders=false, forwarding headers are ignored even on loopback peers.
        MockHttpServletRequest loopbackXff = new MockHttpServletRequest();
        loopbackXff.setRemoteAddr("127.0.0.1");
        loopbackXff.addHeader("X-Forwarded-For", "192.0.2.1");
        loopbackXff.addHeader("X-Forwarded-For", "198.51.100.1, 203.0.113.9, not-an-ip");
        assertThat(SourceAddressKey.fromRequest(loopbackXff).value()).isEqualTo("127.0.0.1");
        assertThat(SourceAddressKey.fromRequest(loopbackXff, false).value()).isEqualTo("127.0.0.1");
        // When trustProxyHeaders=true, loopback peer resolves rightmost valid X-Forwarded-For IP, skipping malformed entries.
        assertThat(SourceAddressKey.fromRequest(loopbackXff, true).value()).isEqualTo("203.0.113.9");

        // ::1 ignores X-Forwarded-For and Forwarded by default; falls back to RFC 7239 Forwarded when trustProxyHeaders=true.
        MockHttpServletRequest loopbackForwarded = new MockHttpServletRequest();
        loopbackForwarded.setRemoteAddr("::1");
        loopbackForwarded.addHeader("X-Forwarded-For", "invalid-only");
        loopbackForwarded.addHeader("Forwarded", "for=unknown, proto=https;for=\"[2001:db8:1:2::99]:8443\"");
        assertThat(SourceAddressKey.fromRequest(loopbackForwarded).value()).isEqualTo("0:0:0:0:0:0:0:0/64");
        assertThat(SourceAddressKey.fromRequest(loopbackForwarded, false).value()).isEqualTo("0:0:0:0:0:0:0:0/64");
        assertThat(SourceAddressKey.fromRequest(loopbackForwarded, true).value()).isEqualTo("2001:db8:1:2:0:0:0:0/64");

        // Forwarded with IPv4:port, missing for= param, or malformed brackets falls back cleanly when trustProxyHeaders=true.
        MockHttpServletRequest ipv4Forwarded = new MockHttpServletRequest();
        ipv4Forwarded.setRemoteAddr("127.0.0.1");
        ipv4Forwarded.addHeader("Forwarded", "proto=https;for=198.51.100.42:443");
        assertThat(SourceAddressKey.fromRequest(ipv4Forwarded).value()).isEqualTo("127.0.0.1");
        assertThat(SourceAddressKey.fromRequest(ipv4Forwarded, true).value()).isEqualTo("198.51.100.42");

        MockHttpServletRequest badForwarded = new MockHttpServletRequest();
        badForwarded.setRemoteAddr("127.0.0.1");
        badForwarded.addHeader("Forwarded", "proto=https;by=proxy, for=[broken");
        assertThat(SourceAddressKey.fromRequest(badForwarded).value()).isEqualTo("127.0.0.1");
        assertThat(SourceAddressKey.fromRequest(badForwarded, true).value()).isEqualTo("127.0.0.1");

        // Non-loopback peer never trusts client-supplied forwarding headers even when trustProxyHeaders=true.
        MockHttpServletRequest directPeer = new MockHttpServletRequest();
        directPeer.setRemoteAddr("203.0.113.50");
        directPeer.addHeader("X-Forwarded-For", "10.0.0.1");
        assertThat(SourceAddressKey.fromRequest(directPeer).value()).isEqualTo("203.0.113.50");
        assertThat(SourceAddressKey.fromRequest(directPeer, true).value()).isEqualTo("203.0.113.50");

        // Non-IP remoteAddr falls back to raw remoteAddr rather than trusting headers.
        MockHttpServletRequest namedPeer = new MockHttpServletRequest();
        namedPeer.setRemoteAddr("proxy.internal");
        namedPeer.addHeader("X-Forwarded-For", "203.0.113.99");
        assertThat(SourceAddressKey.fromRequest(namedPeer).value()).isEqualTo("proxy.internal");
        assertThat(SourceAddressKey.fromRequest(namedPeer, true).value()).isEqualTo("proxy.internal");

        // IPv4-mapped IPv6 address normalizes to canonical dotted-quad IPv4, while malformed literals fall back cleanly.
        assertThat(SourceAddressKey.fromRemoteAddr("::ffff:192.0.2.1").value()).isEqualTo("192.0.2.1");
        assertThat(SourceAddressKey.fromRemoteAddr("0:0:0:0:0:ffff:c000:0201").value()).isEqualTo("192.0.2.1");
        assertThat(SourceAddressKey.fromRemoteAddr("bad:host:literal").value()).isEqualTo("bad:host:literal");

        MockHttpServletRequest blankRemote = new MockHttpServletRequest();
        blankRemote.setRemoteAddr("   ");
        blankRemote.addHeader("X-Forwarded-For", "203.0.113.5");
        assertThat(SourceAddressKey.fromRequest(blankRemote, true).value()).isEqualTo("unknown");

        MockHttpServletRequest blankHeaders = new MockHttpServletRequest();
        blankHeaders.setRemoteAddr("127.0.0.1");
        blankHeaders.addHeader("X-Forwarded-For", "   ");
        blankHeaders.addHeader("Forwarded", "for=\"a\", for=12345, for=1::2::3, for=" + "1".repeat(65));
        assertThat(SourceAddressKey.fromRequest(blankHeaders, true).value()).isEqualTo("127.0.0.1");

        MockHttpServletRequest portlessForwarded = new MockHttpServletRequest();
        portlessForwarded.setRemoteAddr("127.0.0.1");
        portlessForwarded.addHeader("Forwarded", "for=198.51.100.77");
        assertThat(SourceAddressKey.fromRequest(portlessForwarded, true).value()).isEqualTo("198.51.100.77");

        MockHttpServletRequest unclosedQuoteForwarded = new MockHttpServletRequest();
        unclosedQuoteForwarded.setRemoteAddr("127.0.0.1");
        unclosedQuoteForwarded.addHeader("Forwarded", "for=\"");
        assertThat(SourceAddressKey.fromRequest(unclosedQuoteForwarded, true).value()).isEqualTo("127.0.0.1");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0342")
    @Test
    @DisplayName("Covers WebSecuritySettings validation, OwnerSubjectPolicy edge checks, AdminAuthMode parsing, and ticket error branches")
    void coversSecuritySettingsPolicyTicketAndFilterEdgeBranches() throws Exception {
        // AdminAuthMode.parse
        assertThat(AdminAuthMode.parse(null)).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("   ")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("token")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("OIDC")).isEqualTo(AdminAuthMode.OIDC);
        assertThatThrownBy(() -> AdminAuthMode.parse("kerberos")).isInstanceOf(IllegalArgumentException.class);

        // WebSecuritySettings constructors, length/distinct validation, null normalization, constant-time matchers
        WebSecuritySettings thirteenArg = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-token-12345678"),
            SecretValue.of("admin-token-123456"),
            null, null, null, null, null, null, null, null, false, true
        );
        assertThat(thirteenArg.uiEnabled()).isTrue();
        assertThat(thirteenArg.trustProxy()).isFalse();
        assertThat(thirteenArg.adminOrigin()).isEmpty();
        assertThat(thirteenArg.oidcIssuer()).isEmpty();
        assertThat(thirteenArg.oidcClientId()).isEmpty();
        assertThat(thirteenArg.oidcOwnerSubject()).isEmpty();
        assertThat(thirteenArg.bridgeDisplayName()).isEmpty();
        assertThat(thirteenArg.targetDisplayName()).isEmpty();
        assertThat(thirteenArg.matchesMcpToken(null)).isFalse();
        assertThat(thirteenArg.matchesMcpToken("")).isFalse();
        assertThat(thirteenArg.matchesMcpToken("mcp-token-12345678")).isTrue();
        assertThat(thirteenArg.matchesAdminToken("admin-token-123456")).isTrue();

        WebSecuritySettings noTokens = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false
        );
        assertThat(noTokens.matchesMcpToken("anything")).isFalse();
        assertThat(noTokens.matchesAdminToken("anything")).isFalse();

        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of("short"), null, "", "", "", null, "", null, "", "", false
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of("short"), "", "", "", null, "", null, "", "", false
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of("same-token-123456"), SecretValue.of("same-token-123456"),
            "", "", "", null, "", null, "", "", false
        )).isInstanceOf(IllegalArgumentException.class);

        // Canonical WebSecuritySettings validation: negative stepUp, invalid agent IDs, session idle/max bounds, authenticateMcpCaller, ownerConfigFingerprint
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, Duration.ofSeconds(-1), java.util.Map.of(), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, java.util.Map.of(" ", SecretValue.of("agent-token-123456")), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, java.util.Map.of("owner", SecretValue.of("agent-token-123456")), null, null
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, null, Duration.ofSeconds(30), Duration.ofHours(1)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, null, Duration.ofDays(31), Duration.ofDays(31)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, null, Duration.ofMinutes(10), Duration.ofSeconds(30)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, null, Duration.ofMinutes(10), Duration.ofDays(31)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false, false, false,
            null, null, null, null, Duration.ofHours(2), Duration.ofHours(1)
        )).isInstanceOf(IllegalArgumentException.class);

        WebSecuritySettings multiAgent = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-owner-token-1234"),
            SecretValue.of("admin-owner-token-12"),
            "https://admin.example", "", "", null, "", null, "", "", false, true, false,
            SecretValue.of("viewer-token-1234567"),
            SecretValue.of("operator-token-12345"),
            null,
            java.util.Map.of("ci-bot", SecretValue.of("agent-ci-token-12345")),
            null, null
        );
        assertThat(multiAgent.authenticateMcpCaller(null)).isEmpty();
        assertThat(multiAgent.authenticateMcpCaller("")).isEmpty();
        assertThat(multiAgent.authenticateMcpCaller("unknown-token-123456")).isEmpty();
        assertThat(multiAgent.authenticateMcpCaller("mcp-owner-token-1234")).isPresent()
            .get().extracting(io.github.jaeseongs95.opermand.domain.id.OwnerId::value).isEqualTo("owner");
        assertThat(multiAgent.authenticateMcpCaller("agent-ci-token-12345")).isPresent()
            .get().extracting(io.github.jaeseongs95.opermand.domain.id.OwnerId::value).isEqualTo("mcp:ci-bot");
        assertThat(multiAgent.matchesViewerToken("viewer-token-1234567")).isTrue();
        assertThat(multiAgent.matchesOperatorToken("operator-token-12345")).isTrue();
        assertThat(multiAgent.ownerConfigFingerprint()).hasSize(64);
        assertThat(noTokens.ownerConfigFingerprint()).hasSize(64).isNotEqualTo(multiAgent.ownerConfigFingerprint());
        WebSecuritySettings oidcFp = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://admin.example",
            "https://idp.example", "cid", SecretValue.of("sec"), "owner-sub", null, "", "", false
        );
        assertThat(oidcFp.ownerConfigFingerprint()).hasSize(64).isNotEqualTo(multiAgent.ownerConfigFingerprint());

        // OwnerSubjectPolicy missing issuer, missing subject, whitespace subject, and TOKEN-mode non-owner checks
        WebSecuritySettings noIssuerOidc = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://a.test", "", "cid", SecretValue.of("sec"), "sub1", null, "", "", false
        );
        assertThatThrownBy(() -> new OwnerSubjectPolicy(noIssuerOidc)).isInstanceOf(IllegalStateException.class);
        WebSecuritySettings noSubjectOidc = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://a.test", "https://idp.test", "cid", SecretValue.of("sec"), "", null, "", "", false
        );
        assertThatThrownBy(() -> new OwnerSubjectPolicy(noSubjectOidc)).isInstanceOf(IllegalStateException.class);
        WebSecuritySettings spaceSubjectOidc = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://a.test", "https://idp.test", "cid", SecretValue.of("sec"), "sub 1", null, "", "", false
        );
        assertThatThrownBy(() -> new OwnerSubjectPolicy(spaceSubjectOidc)).isInstanceOf(IllegalStateException.class);

        OwnerSubjectPolicy tokenModePolicy = new OwnerSubjectPolicy(noTokens);
        assertThat(tokenModePolicy.isAllowedOwner("https://idp.test", "sub1")).isFalse();

        WebSecuritySettings validOidc = new WebSecuritySettings(
            AdminAuthMode.OIDC, null, null, "https://a.test", "https://idp.test", "cid", SecretValue.of("sec"), "sub1", null, "", "", false
        );
        OwnerSubjectPolicy oidcPolicy = new OwnerSubjectPolicy(validOidc);
        assertThat(oidcPolicy.isAllowedOwner(null, "sub1")).isFalse();
        assertThat(oidcPolicy.isAllowedOwner("https://idp.test", null)).isFalse();

        // UiTicketSigner ephemeral key, shorter artifact expiry, malformed download/card tickets, consumed HEAD, expired pruning
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T00:00:00Z"));
        UiTicketSigner ephemeralSigner = new UiTicketSigner(noTokens, clock);
        String shortDl = ephemeralSigner.signDownloadTicket("a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), clock.instant().plusSeconds(60));
        assertThat(ephemeralSigner.verifyDownloadTicket(null, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
        assertThat(ephemeralSigner.verifyDownloadTicket("   ", "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
        assertThat(ephemeralSigner.verifyDownloadTicket("nodot", "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
        assertThat(ephemeralSigner.verifyDownloadTicket(".leading", "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
        assertThat(ephemeralSigner.verifyDownloadTicket("1.2.3", "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();
        assertThat(ephemeralSigner.verifyDownloadTicket("abc.sig", "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();

        assertThat(ephemeralSigner.verifyDownloadTicket(shortDl, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), true)).isTrue();
        // HEAD after consumed returns false
        assertThat(ephemeralSigner.verifyDownloadTicket(shortDl, "a".repeat(48), "b".repeat(64), "c".repeat(32), "prod", "d".repeat(64), false)).isFalse();

        // Advance past shortDl expiry so pruneExpiredConsumed removes it when verifying a newer ticket
        String laterDl = ephemeralSigner.signDownloadTicket("a".repeat(48), "b".repeat(64), "f".repeat(32), "prod", "d".repeat(64), clock.instant().plusSeconds(300));
        clock.advance(Duration.ofSeconds(120));
        assertThat(ephemeralSigner.verifyDownloadTicket(laterDl, "a".repeat(48), "b".repeat(64), "f".repeat(32), "prod", "d".repeat(64), false)).isTrue();

        assertThat(ephemeralSigner.verifyCardTicket(null, CardTicketScope.TRANSFER, "id")).isFalse();
        assertThat(ephemeralSigner.verifyCardTicket(" ", CardTicketScope.TRANSFER, "id")).isFalse();
        assertThat(ephemeralSigner.verifyCardTicket("nodot", CardTicketScope.TRANSFER, "id")).isFalse();
        assertThat(ephemeralSigner.verifyCardTicket(".sig", CardTicketScope.TRANSFER, "id")).isFalse();
        assertThat(ephemeralSigner.verifyCardTicket("1.2.3", CardTicketScope.TRANSFER, "id")).isFalse();
        assertThat(ephemeralSigner.verifyCardTicket("notnum.sig", CardTicketScope.TRANSFER, "id")).isFalse();
        String card = ephemeralSigner.signCardTicket(CardTicketScope.TRANSFER, "id", Duration.ofSeconds(30));
        clock.advance(Duration.ofSeconds(60));
        assertThat(ephemeralSigner.verifyCardTicket(card, CardTicketScope.TRANSFER, "id")).isFalse();

        // LoginThrottle expiry reset + eviction above 4096 entries
        LoginThrottle throttle = new LoginThrottle(clock);
        SourceAddressKey src = SourceAddressKey.fromRemoteAddr("198.51.100.1");
        for (int i = 0; i < 5; i++) {
            throttle.recordFailure(src);
        }
        assertThat(throttle.checkRetryAfterSeconds(src)).isPositive();
        clock.advance(Duration.ofSeconds(20));
        assertThat(throttle.checkRetryAfterSeconds(src)).isZero();
        clock.advance(Duration.ofMinutes(16));
        assertThat(throttle.recordFailure(src)).isZero();

        for (int i = 0; i < 4096; i++) {
            throttle.recordFailure(new SourceAddressKey("src-" + i));
        }
        clock.advance(Duration.ofMinutes(16));
        assertThat(throttle.recordFailure(new SourceAddressKey("src-evict-trigger"))).isZero();

        // PreAuthSessionGuard re-registering existing session, null release, and sessionDestroyed
        PreAuthSessionGuard guard = new PreAuthSessionGuard();
        MockHttpSession pre = new MockHttpSession();
        assertThat(guard.registerPreAuthSession(pre)).isTrue();
        assertThat(guard.registerPreAuthSession(pre)).isTrue();
        guard.release(null);
        guard.sessionDestroyed(null);
        guard.sessionDestroyed(new jakarta.servlet.http.HttpSessionEvent(pre));
        assertThat(guard.activePreAuthCount()).isZero();

        // BrowserSessionAdapter null session & missing timestamp attributes
        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(clock);
        assertThat(sessionAdapter.isAuthenticatedSession(null)).isFalse();
        MockHttpSession corruptSession = new MockHttpSession();
        corruptSession.setAttribute("opermand.session.authenticated", Boolean.TRUE);
        assertThat(sessionAdapter.isExpired(corruptSession)).isTrue();

        // AdminRequestPolicy empty adminOrigin & null method
        AdminRequestPolicy emptyOriginPolicy = new AdminRequestPolicy(noTokens);
        assertThat(emptyOriginPolicy.isUnsafeMethod(null)).isFalse();
        MockHttpServletRequest reqWithOrigin = new MockHttpServletRequest("POST", "/api/x");
        reqWithOrigin.addHeader("Origin", "https://evil.example");
        assertThat(emptyOriginPolicy.hasMatchingRequiredOrigin(reqWithOrigin)).isFalse();
        assertThat(emptyOriginPolicy.isOptionalOriginAllowed(reqWithOrigin)).isFalse();

        // AdminRouteMatchers edge paths
        AdminRouteMatchers routes = new AdminRouteMatchers();
        MockHttpServletRequest maintBearer = new MockHttpServletRequest("GET", "/api/maintenance/status");
        maintBearer.setServletPath("/api/maintenance/status");
        maintBearer.addHeader("Authorization", "Bearer tok");
        assertThat(routes.bearerApi().matches(maintBearer)).isFalse();

        MockHttpServletRequest emptyAsset = new MockHttpServletRequest("GET", "/assets/");
        emptyAsset.setServletPath("/assets/");
        assertThat(routes.staticResources().matches(emptyAsset)).isFalse();
        MockHttpServletRequest badExtAsset = new MockHttpServletRequest("GET", "/assets/readme.txt");
        badExtAsset.setServletPath("/assets/readme.txt");
        assertThat(routes.staticResources().matches(badExtAsset)).isFalse();
        MockHttpServletRequest dotSegAsset = new MockHttpServletRequest("GET", "/assets/.hidden.js");
        dotSegAsset.setServletPath("/assets/.hidden.js");
        assertThat(routes.staticResources().matches(dotSegAsset)).isFalse();
        MockHttpServletRequest postAsset = new MockHttpServletRequest("POST", "/assets/app.js");
        postAsset.setServletPath("/assets/app.js");
        assertThat(routes.staticResources().matches(postAsset)).isFalse();
        MockHttpServletRequest okAsset = new MockHttpServletRequest("HEAD", "/assets/sub/app.js");
        okAsset.setServletPath("/assets/sub/app.js");
        assertThat(routes.staticResources().matches(okAsset)).isTrue();

        MockHttpServletRequest oidcStartReq = new MockHttpServletRequest("GET", OidcAdminAuthMethod.AUTHORIZATION_START_PATH);
        oidcStartReq.setServletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH);
        assertThat(routes.loginEndpoints().matches(oidcStartReq)).isTrue();
        MockHttpServletRequest oidcCbReq = new MockHttpServletRequest("GET", OidcAdminAuthMethod.CALLBACK_PATH);
        oidcCbReq.setServletPath(OidcAdminAuthMethod.CALLBACK_PATH);
        assertThat(routes.loginEndpoints().matches(oidcCbReq)).isTrue();
        MockHttpServletRequest withPathInfoBase = new MockHttpServletRequest("GET", "/api/targets");
        withPathInfoBase.setPathInfo("/api/targets");
        jakarta.servlet.http.HttpServletRequest withPathInfo = new jakarta.servlet.http.HttpServletRequestWrapper(withPathInfoBase) {
            @Override
            public String getServletPath() {
                return null;
            }
        };
        assertThat(routes.pathOf(withPathInfo)).isEqualTo("/api/targets");
        jakarta.servlet.http.HttpServletRequest nullBoth = new jakarta.servlet.http.HttpServletRequestWrapper(new MockHttpServletRequest()) {
            @Override
            public String getServletPath() {
                return null;
            }
        };
        assertThat(routes.pathOf(nullBoth)).isEmpty();

        // AdminPrincipal, OwnerSubjectRejectedException, TokenLoginFilter edge paths
        AdminPrincipal.OwnerSession os = new AdminPrincipal.OwnerSession("s1");
        assertThat(os.subject()).isEqualTo("s1");
        AdminPrincipal.OwnerToken ot = new AdminPrincipal.OwnerToken();
        assertThat(ot.ownerIdentity()).isEqualTo("owner");
        OwnerSubjectRejectedException osre = new OwnerSubjectRejectedException(null, null);
        assertThat(osre.issuer()).isEmpty();
        assertThat(osre.subject()).isEmpty();

        WebSecuritySettings tokenSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of("admin-secret-token-1234"),
            "https://admin.opermand.test", "", "", null, "", null, "", "", false
        );
        LoginThrottle filterThrottle = new LoginThrottle(clock);
        java.util.List<String> recordedKeys = new java.util.ArrayList<>();
        LoginRefusalRecorder recorder = recordingRefusalRecorder(recordedKeys, clock);
        SourceAddressKey sampleSrc = SourceAddressKey.fromRemoteAddr("198.51.100.77");
        recorder.recordOwnerMismatch(sampleSrc, "https://idp\u0000\r\n.example/\uD800", "sub\u0000\uDC00-\uD83D\uDE00");
        String boundaryIssuer = "i".repeat(253 - "OWNER_MISMATCH:".length());
        recorder.recordOwnerMismatch(sampleSrc, boundaryIssuer, "\uD83D\uDE00tail");
        String fullBudgetIssuer = "i".repeat(254 - "OWNER_MISMATCH:".length());
        recorder.recordOwnerMismatch(sampleSrc, fullBudgetIssuer, "\uD83D\uDE00tail");
        recorder.recordOwnerMismatch(sampleSrc, "a".repeat(100_000), "b".repeat(100_000));
        assertThat(recordedKeys).hasSize(4);
        assertThat(recordedKeys.getFirst())
            .doesNotContain("\u0000", "\r", "\n")
            .contains("\uD83D\uDE00")
            .satisfies(k -> assertThat(io.github.jaeseongs95.opermand.domain.text.Utf8Text.isWellFormed(k)).isTrue());
        assertThat(recordedKeys.get(1))
            .hasSize(254)
            .doesNotContain("\uD83D\uDE00")
            .satisfies(k -> assertThat(io.github.jaeseongs95.opermand.domain.text.Utf8Text.isWellFormed(k)).isTrue());
        assertThat(recordedKeys.get(2))
            .hasSize(255)
            .endsWith("|")
            .doesNotContain("\uD83D\uDE00")
            .satisfies(k -> assertThat(io.github.jaeseongs95.opermand.domain.text.Utf8Text.isWellFormed(k)).isTrue());
        assertThat(recordedKeys.get(3))
            .hasSizeLessThanOrEqualTo(255)
            .satisfies(k -> assertThat(io.github.jaeseongs95.opermand.domain.text.Utf8Text.isWellFormed(k)).isTrue());
        TokenLoginFilter filter = new TokenLoginFilter(
            tokenSettings,
            new AdminRequestPolicy(tokenSettings),
            filterThrottle,
            recorder,
            new PreAuthSessionGuard(),
            new BrowserSessionAdapter(clock),
            new SecurityRefusal(tools.jackson.databind.json.JsonMapper.builder().build())
        );

        // Missing/bad Origin -> 403 ORIGIN_REJECTED
        MockHttpServletRequest badOriginLogin = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
        badOriginLogin.setServletPath(TokenLoginFilter.LOGIN_PATH);
        org.springframework.mock.web.MockHttpServletResponse badOriginResp = new org.springframework.mock.web.MockHttpServletResponse();
        org.springframework.mock.web.MockFilterChain badOriginChain = new org.springframework.mock.web.MockFilterChain();
        filter.doFilter(badOriginLogin, badOriginResp, badOriginChain);
        assertThat(badOriginChain.getRequest()).isNull();
        assertThat(badOriginResp.getStatus()).isEqualTo(403);
        assertThat(badOriginResp.getContentAsString()).isEqualTo(
            "{\"detail\":null,\"instance\":null,\"properties\":{\"code\":\"ORIGIN_REJECTED\",\"retryable\":false,\"executionAttempted\":false},\"status\":403,\"title\":\"ORIGIN_REJECTED\",\"type\":\"urn:opermand:error:ORIGIN_REJECTED\"}"
        );
        assertThat(badOriginResp.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(badOriginResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        // Trigger throttle and hit throttled branch
        for (int i = 0; i < 6; i++) {
            MockHttpServletRequest badTok = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
            badTok.setServletPath(TokenLoginFilter.LOGIN_PATH);
            badTok.setRemoteAddr("198.51.100.88");
            badTok.addHeader("Origin", "https://admin.opermand.test");
            badTok.setContentType("application/x-www-form-urlencoded");
            badTok.setParameter("token", "wrong");
            org.springframework.mock.web.MockHttpServletResponse resp = new org.springframework.mock.web.MockHttpServletResponse();
            org.springframework.mock.web.MockFilterChain tokChain = new org.springframework.mock.web.MockFilterChain();
            filter.doFilter(badTok, resp, tokChain);
            assertThat(tokChain.getRequest()).isNull();
            assertThat(resp.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            if (i >= 4) {
                assertThat(resp.getStatus()).isEqualTo(429);
                var throttledNode = tools.jackson.databind.json.JsonMapper.builder().build().readTree(resp.getContentAsString());
                assertThat(throttledNode.path("status").asInt()).isEqualTo(429);
                assertThat(throttledNode.path("title").asString()).isEqualTo("LOGIN_THROTTLED");
                assertThat(throttledNode.path("properties").path("code").asString()).isEqualTo("LOGIN_THROTTLED");
            } else {
                assertThat(resp.getStatus()).isEqualTo(401);
                var unauthNode = tools.jackson.databind.json.JsonMapper.builder().build().readTree(resp.getContentAsString());
                assertThat(unauthNode.path("status").asInt()).isEqualTo(401);
                assertThat(unauthNode.path("title").asString()).isEqualTo("UNAUTHENTICATED");
                assertThat(unauthNode.path("properties").path("code").asString()).isEqualTo("UNAUTHENTICATED");
            }
        }

        // Valid login with existing session promotes previousSessionId
        MockHttpServletRequest okLogin = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
        okLogin.setServletPath(TokenLoginFilter.LOGIN_PATH);
        okLogin.setRemoteAddr("198.51.100.89");
        okLogin.addHeader("Origin", "https://admin.opermand.test");
        okLogin.setContentType("application/x-www-form-urlencoded");
        okLogin.setParameter("token", "admin-secret-token-1234");
        okLogin.setSession(new MockHttpSession());
        org.springframework.mock.web.MockHttpServletResponse okResp = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(okLogin, okResp, new org.springframework.mock.web.MockFilterChain());
        assertThat(okResp.getStatus()).isEqualTo(302);

        // Raw form body: wrong Content-Type, gzip Content-Encoding, oversize, invalid UTF-8, duplicate token, unexpected param -> 401
        String validBody = "token=admin-secret-token-1234";
        String[] rawCases = {
            "text/plain", "", validBody,
            "application/x-www-form-urlencoded", "gzip", validBody,
            "application/x-www-form-urlencoded", "", "token=" + "x".repeat(5_000),
            "application/x-www-form-urlencoded", "", "token=wrong&token=admin-secret-token-1234",
            "application/x-www-form-urlencoded", "", "token=admin-secret-token-1234&extra=1"
        };
        for (int i = 0; i < rawCases.length; i += 3) {
            MockHttpServletRequest rejected = rawFormLoginRequest(
                "198.51.100." + (100 + i),
                rawCases[i],
                rawCases[i + 1],
                rawCases[i + 2].getBytes(java.nio.charset.StandardCharsets.UTF_8)
            );
            org.springframework.mock.web.MockHttpServletResponse rejectedResp = new org.springframework.mock.web.MockHttpServletResponse();
            org.springframework.mock.web.MockFilterChain rejectedChain = new org.springframework.mock.web.MockFilterChain();
            filter.doFilter(rejected, rejectedResp, rejectedChain);
            assertThat(rejectedChain.getRequest()).as("case %d", i / 3).isNull();
            assertThat(rejectedResp.getStatus()).as("case %d", i / 3).isEqualTo(401);
            var rejectedNode = tools.jackson.databind.json.JsonMapper.builder().build().readTree(rejectedResp.getContentAsString());
            assertThat(rejectedNode.path("status").asInt()).as("case %d", i / 3).isEqualTo(401);
            assertThat(rejectedNode.path("title").asString()).as("case %d", i / 3).isEqualTo("UNAUTHENTICATED");
            assertThat(rejectedNode.path("properties").path("code").asString()).as("case %d", i / 3).isEqualTo("UNAUTHENTICATED");
            assertThat(rejectedResp.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(rejectedResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }
        MockHttpServletRequest badUtf8Login = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
        badUtf8Login.setServletPath(TokenLoginFilter.LOGIN_PATH);
        badUtf8Login.setRemoteAddr("198.51.100.130");
        badUtf8Login.addHeader("Origin", "https://admin.opermand.test");
        badUtf8Login.setContentType("application/x-www-form-urlencoded");
        badUtf8Login.setContent(new byte[] {'t', 'o', 'k', 'e', 'n', '=', (byte) 0xC3, (byte) 0x28});
        org.springframework.mock.web.MockHttpServletResponse badUtf8Resp = new org.springframework.mock.web.MockHttpServletResponse();
        org.springframework.mock.web.MockFilterChain badUtf8Chain = new org.springframework.mock.web.MockFilterChain();
        filter.doFilter(badUtf8Login, badUtf8Resp, badUtf8Chain);
        assertThat(badUtf8Chain.getRequest()).isNull();
        assertThat(badUtf8Resp.getStatus()).isEqualTo(401);
        var badUtf8Node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(badUtf8Resp.getContentAsString());
        assertThat(badUtf8Node.path("status").asInt()).isEqualTo(401);
        assertThat(badUtf8Node.path("title").asString()).isEqualTo("UNAUTHENTICATED");
        assertThat(badUtf8Node.path("properties").path("code").asString()).isEqualTo("UNAUTHENTICATED");
        assertThat(badUtf8Resp.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(badUtf8Resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        // Valid raw form body succeeds with 302
        MockHttpServletRequest rawOkLogin = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
        rawOkLogin.setServletPath(TokenLoginFilter.LOGIN_PATH);
        rawOkLogin.setRemoteAddr("198.51.100.131");
        rawOkLogin.addHeader("Origin", "https://admin.opermand.test");
        rawOkLogin.setContentType("application/x-www-form-urlencoded; charset=utf-8");
        rawOkLogin.setContent(validBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.springframework.mock.web.MockHttpServletResponse rawOkResp = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(rawOkLogin, rawOkResp, new org.springframework.mock.web.MockFilterChain());
        assertThat(rawOkResp.getStatus()).isEqualTo(302);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0343")
    @Test
    @DisplayName("SourceAddressKey rejects hex hostnames and non-canonical IPv4 literals without DNS and preserves throttling")
    void sourceAddressKeyRejectsHexHostnamesAndNonCanonicalIpv4WithoutDns() {
        List<String> rejectedLiterals = List.of(
            "cafe.de",
            "dead.beef",
            "ab.cd",
            "0001.beef.de",
            "example.com",
            "0177.0.0.1",
            "192.0.2.01",
            "2130706433",
            "1.2.3",
            "127.1",
            "100.200.300",
            "1.2.3.4.5",
            "1.2.3.",
            ".1.2.3",
            "999.0.0.1",
            "192.0.2.1%eth0",
            "::ffff:0177.0.0.1",
            "::ffff:192.0.2.01",
            "[::1]",
            "%a:b"
        );
        for (String rejected : rejectedLiterals) {
            MockHttpServletRequest xffReq = new MockHttpServletRequest();
            xffReq.setRemoteAddr("127.0.0.1");
            xffReq.addHeader("X-Forwarded-For", "198.51.100.25, " + rejected);
            assertThat(SourceAddressKey.fromRequest(xffReq, true).value())
                .as("X-Forwarded-For entry %s must be skipped in favor of rightmost valid IP literal", rejected)
                .isEqualTo("198.51.100.25");

            MockHttpServletRequest xffOnlyBad = new MockHttpServletRequest();
            xffOnlyBad.setRemoteAddr("127.0.0.1");
            xffOnlyBad.addHeader("X-Forwarded-For", rejected);
            assertThat(SourceAddressKey.fromRequest(xffOnlyBad, true).value())
                .as("Invalid X-Forwarded-For literal %s must fall back to loopback peer", rejected)
                .isEqualTo("127.0.0.1");
        }

        // Loopback detection accepts canonical IPv4, IPv6, and IPv4-mapped IPv6 loopback, and rejects non-canonical/host forms.
        MockHttpServletRequest mappedLoopback = new MockHttpServletRequest();
        mappedLoopback.setRemoteAddr("::ffff:127.0.0.1");
        mappedLoopback.addHeader("X-Forwarded-For", "203.0.113.19");
        assertThat(SourceAddressKey.fromRequest(mappedLoopback, true).value()).isEqualTo("203.0.113.19");

        for (String nonLoopbackRemote : List.of("127.1", "0177.0.0.1", "2130706433", "cafe.de", "localhost")) {
            MockHttpServletRequest nonLoopbackReq = new MockHttpServletRequest();
            nonLoopbackReq.setRemoteAddr(nonLoopbackRemote);
            nonLoopbackReq.addHeader("X-Forwarded-For", "203.0.113.44");
            assertThat(SourceAddressKey.fromRequest(nonLoopbackReq, true).value())
                .as("Non-canonical or hostname remoteAddr %s must not be trusted as loopback", nonLoopbackRemote)
                .isEqualTo(nonLoopbackRemote);
        }

        // IPv4 dotted-quad boundary and IPv6 /64 normalization
        assertThat(SourceAddressKey.fromRemoteAddr("0.0.0.0").value()).isEqualTo("0.0.0.0");
        assertThat(SourceAddressKey.fromRemoteAddr("255.255.255.255").value()).isEqualTo("255.255.255.255");
        assertThat(SourceAddressKey.fromRemoteAddr("2001:db8:abcd:0012:1111:2222:3333:4444").value())
            .isEqualTo("2001:db8:abcd:12:0:0:0:0/64");

        // Rotating hex hostnames or non-canonical IPv4 in X-Forwarded-For cannot evade LoginThrottle
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        LoginThrottle throttle = new LoginThrottle(clock);
        List<String> rotatingInjections = List.of("cafe.de", "dead.beef", "ab.cd", "0177.0.0.1", "2130706433");
        long retryAfter = 0L;
        for (String injected : rotatingInjections) {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.setRemoteAddr("127.0.0.1");
            req.addHeader("X-Forwarded-For", "198.51.100.77, " + injected);
            retryAfter = throttle.recordFailure(SourceAddressKey.fromRequest(req, true));
        }
        assertThat(retryAfter).isEqualTo(15L);
        assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr("198.51.100.77"))).isPositive();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0344")
    @Test
    @DisplayName("CardTicketScope round-trips every wire value, exposes card metadata fields, and rejects unknown values")
    void cardTicketScopeWireValuesAndMetadataFields() {
        for (CardTicketScope scope : CardTicketScope.values()) {
            assertThat(CardTicketScope.fromWireValue(scope.wireValue())).contains(scope);
            assertThat(scope.cardMetaField()).isNotBlank();
        }
        assertThat(CardTicketScope.APPROVAL_DECIDE.wireValue()).isEqualTo("approval:decide");
        assertThat(CardTicketScope.APPROVAL_DECIDE.cardMetaField()).isEqualTo("decisionTicket");
        assertThat(CardTicketScope.APPROVAL_DOWNLOAD.wireValue()).isEqualTo("approval:download");
        assertThat(CardTicketScope.APPROVAL_DOWNLOAD.cardMetaField()).isEqualTo("downloadTicket");
        assertThat(CardTicketScope.APPROVAL_OUTPUT.wireValue()).isEqualTo("approval:output");
        assertThat(CardTicketScope.APPROVAL_OUTPUT.cardMetaField()).isEqualTo("outputTicket");
        assertThat(CardTicketScope.TRANSFER.wireValue()).isEqualTo("transfer");
        assertThat(CardTicketScope.TRANSFER.cardMetaField()).isEqualTo("bootstrapTicket");
        assertThat(CardTicketScope.UPLOAD.wireValue()).isEqualTo("upload");
        assertThat(CardTicketScope.UPLOAD.cardMetaField()).isEqualTo("uploadTicket");
        assertThat(CardTicketScope.fromWireValue(null)).isEmpty();
        assertThat(CardTicketScope.fromWireValue("")).isEmpty();
        assertThat(CardTicketScope.fromWireValue("approval")).isEmpty();
        assertThat(CardTicketScope.fromWireValue("TRANSFER")).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0345")
    @Test
    @DisplayName("AdminRequestPolicy rejects multiple, comma-delimited, whitespace-containing, or blank Origin headers fail-closed")
    void adminRequestPolicyRejectsMultipleOrAmbiguousOriginHeaders() {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of("admin-secret-token-012345"), "https://127.0.0.1",
            "", "", null, "", null, "", "", false
        );
        AdminRequestPolicy policy = new AdminRequestPolicy(settings);

        MockHttpServletRequest singleAllowed = new MockHttpServletRequest("POST", "/api/test");
        singleAllowed.addHeader(HttpHeaders.ORIGIN, "https://127.0.0.1");
        assertThat(policy.hasMatchingRequiredOrigin(singleAllowed)).isTrue();
        assertThat(policy.isOptionalOriginAllowed(singleAllowed)).isTrue();

        MockHttpServletRequest absentOrigin = new MockHttpServletRequest("GET", "/api/test");
        assertThat(policy.hasMatchingRequiredOrigin(absentOrigin)).isFalse();
        assertThat(policy.isOptionalOriginAllowed(absentOrigin)).isTrue();

        MockHttpServletRequest dualOrigin = new MockHttpServletRequest("POST", "/api/test");
        dualOrigin.addHeader(HttpHeaders.ORIGIN, "https://127.0.0.1");
        dualOrigin.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        assertThat(policy.hasMatchingRequiredOrigin(dualOrigin)).isFalse();
        assertThat(policy.isOptionalOriginAllowed(dualOrigin)).isFalse();

        MockHttpServletRequest duplicateSameOrigin = new MockHttpServletRequest("POST", "/api/test");
        duplicateSameOrigin.addHeader(HttpHeaders.ORIGIN, "https://127.0.0.1");
        duplicateSameOrigin.addHeader(HttpHeaders.ORIGIN, "https://127.0.0.1");
        assertThat(policy.hasMatchingRequiredOrigin(duplicateSameOrigin)).isFalse();
        assertThat(policy.isOptionalOriginAllowed(duplicateSameOrigin)).isFalse();

        for (String ambiguous : List.of(
            "https://127.0.0.1, https://evil.example",
            "https://127.0.0.1 https://evil.example",
            "   ",
            ""
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/test");
            req.addHeader(HttpHeaders.ORIGIN, ambiguous);
            assertThat(policy.hasMatchingRequiredOrigin(req)).as("required origin: %s", ambiguous).isFalse();
            assertThat(policy.isOptionalOriginAllowed(req)).as("optional origin: %s", ambiguous).isFalse();
        }
    }

    private static LoginRefusalRecorder recordingRefusalRecorder(List<String> recordedKeys, Clock clock) {
        io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog recordingStreakLog = new io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog() {
            @Override
            public void record(io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {
                recordedKeys.add(subjectKey);
            }

            @Override
            public void closeOpen(io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind, String sourceKey, Instant at) {
            }
        };
        return new LoginRefusalRecorder(recordingStreakLog, clock);
    }

    private static MockHttpServletRequest rawFormLoginRequest(String remoteAddr, String contentType, String contentEncoding, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", TokenLoginFilter.LOGIN_PATH);
        request.setServletPath(TokenLoginFilter.LOGIN_PATH);
        request.setRemoteAddr(remoteAddr);
        request.addHeader("Origin", "https://admin.opermand.test");
        request.setContentType(contentType);
        if (!contentEncoding.isEmpty()) {
            request.addHeader("Content-Encoding", contentEncoding);
        }
        request.setContent(body);
        return request;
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-1022")
    @Test
    @DisplayName("RFC 7239 Forwarded takes precedence over X-Forwarded-For and VIEWER is denied GET /api/{id}/source")
    void forwardedHeaderPrecedenceAndViewerSourceDenied() {
        MockHttpServletRequest bothHeaders = new MockHttpServletRequest();
        bothHeaders.setRemoteAddr("127.0.0.1");
        bothHeaders.addHeader("X-Forwarded-For", "198.51.100.11");
        bothHeaders.addHeader("Forwarded", "for=203.0.113.22");
        assertThat(SourceAddressKey.fromRequest(bothHeaders, true).value()).isEqualTo("203.0.113.22");

        MockHttpServletRequest invalidForwardedFallback = new MockHttpServletRequest();
        invalidForwardedFallback.setRemoteAddr("127.0.0.1");
        invalidForwardedFallback.addHeader("Forwarded", "for=not-an-ip");
        invalidForwardedFallback.addHeader("X-Forwarded-For", "198.51.100.33");
        assertThat(SourceAddressKey.fromRequest(invalidForwardedFallback, true).value()).isEqualTo("198.51.100.33");

        AdminRouteMatchers matchers = new AdminRouteMatchers();
        MockHttpServletRequest sourceReq = new MockHttpServletRequest("GET", "/api/" + "a".repeat(48) + "/source");
        sourceReq.setServletPath("/api/" + "a".repeat(48) + "/source");
        assertThat(matchers.viewerAllowed().matches(sourceReq)).isFalse();
        assertThat(matchers.operatorAllowed().matches(sourceReq)).isFalse();
        assertThat(matchers.ownerOrDevice().matches(sourceReq)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1026")
    @Test
    @DisplayName("TokenLoginFilter, McpBearerFilter, and SessionProbeController do not extend lockout on blocked retries and recover after expiry")
    void blockedRetriesDoNotExtendThrottleLockoutAcrossWebAuthEndpoints() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2027-01-01T00:00:00Z"));
        String adminToken = "admin-secret-token-1234";
        String mcpToken = "mcp-secret-token-123456";
        String origin = "https://admin.opermand.test";
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of(mcpToken), SecretValue.of(adminToken),
            origin, "", "", null, "", null, "", "", false
        );
        LoginThrottle throttle = new LoginThrottle(clock);
        LoginRefusalRecorder recorder = recordingRefusalRecorder(new ArrayList<>(), clock);
        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(clock);
        SecurityRefusal securityRefusal = new SecurityRefusal(tools.jackson.databind.json.JsonMapper.builder().build());

        // 1. TokenLoginFilter: 5 failures -> 15s lockout; blocked retries at +5s and +10s decrease Retry-After without extending lockout
        TokenLoginFilter loginFilter = new TokenLoginFilter(
            settings,
            new AdminRequestPolicy(settings),
            throttle,
            recorder,
            new PreAuthSessionGuard(),
            sessionAdapter,
            securityRefusal
        );
        String loginIp = "198.51.100.201";
        for (int i = 1; i <= LoginThrottle.FAILURE_THRESHOLD; i++) {
            MockHttpServletResponse resp = new MockHttpServletResponse();
            loginFilter.doFilter(rawFormLoginRequest(loginIp, "application/x-www-form-urlencoded", "", "token=wrong".getBytes(StandardCharsets.UTF_8)), resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(i < LoginThrottle.FAILURE_THRESHOLD ? 401 : 429);
            if (i == LoginThrottle.FAILURE_THRESHOLD) {
                assertThat(Long.parseLong(resp.getHeader("Retry-After"))).isEqualTo(15L);
            }
        }
        clock.advance(Duration.ofSeconds(5));
        MockHttpServletResponse loginBlocked1 = new MockHttpServletResponse();
        loginFilter.doFilter(rawFormLoginRequest(loginIp, "application/x-www-form-urlencoded", "", ("token=" + adminToken).getBytes(StandardCharsets.UTF_8)), loginBlocked1, new MockFilterChain());
        assertThat(loginBlocked1.getStatus()).isEqualTo(429);
        long loginRetry1 = Long.parseLong(loginBlocked1.getHeader("Retry-After"));
        assertThat(loginRetry1).isLessThanOrEqualTo(11L);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletResponse loginBlocked2 = new MockHttpServletResponse();
        loginFilter.doFilter(rawFormLoginRequest(loginIp, "application/x-www-form-urlencoded", "", ("token=" + adminToken).getBytes(StandardCharsets.UTF_8)), loginBlocked2, new MockFilterChain());
        assertThat(loginBlocked2.getStatus()).isEqualTo(429);
        long loginRetry2 = Long.parseLong(loginBlocked2.getHeader("Retry-After"));
        assertThat(loginRetry2).isLessThan(loginRetry1);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletResponse loginRecovered = new MockHttpServletResponse();
        loginFilter.doFilter(rawFormLoginRequest(loginIp, "application/x-www-form-urlencoded", "", ("token=" + adminToken).getBytes(StandardCharsets.UTF_8)), loginRecovered, new MockFilterChain());
        assertThat(loginRecovered.getStatus()).isEqualTo(302);
        assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(loginIp).scoped("login"))).isZero();

        // Post-expiry real failure still escalates exponential backoff (15s -> 30s)
        String escalateIp = "198.51.100.202";
        for (int i = 1; i <= LoginThrottle.FAILURE_THRESHOLD; i++) {
            MockHttpServletResponse resp = new MockHttpServletResponse();
            loginFilter.doFilter(rawFormLoginRequest(escalateIp, "application/x-www-form-urlencoded", "", "token=wrong".getBytes(StandardCharsets.UTF_8)), resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(i < LoginThrottle.FAILURE_THRESHOLD ? 401 : 429);
        }
        clock.advance(Duration.ofSeconds(15));
        MockHttpServletResponse loginEscalated = new MockHttpServletResponse();
        loginFilter.doFilter(rawFormLoginRequest(escalateIp, "application/x-www-form-urlencoded", "", "token=still-wrong".getBytes(StandardCharsets.UTF_8)), loginEscalated, new MockFilterChain());
        assertThat(loginEscalated.getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(loginEscalated.getHeader("Retry-After"))).isEqualTo(30L);

        // 2. McpBearerFilter: blocked retries do not extend lockout; valid MCP token recovers immediately after 15s
        McpSecurityConfiguration mcpConfig = new McpSecurityConfiguration();
        org.springframework.beans.factory.ObjectProvider<Clock> clockProvider = new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public Clock getIfAvailable() { return clock; }
        };
        org.springframework.beans.factory.ObjectProvider<LoginThrottle> throttleProvider = new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public LoginThrottle getIfAvailable() { return throttle; }
        };
        jakarta.servlet.Filter mcpFilter = mcpConfig.mcpSecurityFilterChain(settings, clockProvider, null, null, throttleProvider).getFilters().getFirst();
        String mcpIp = "198.51.100.203";
        for (int i = 1; i <= LoginThrottle.FAILURE_THRESHOLD; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.setRemoteAddr(mcpIp);
            req.addHeader("Authorization", "Bearer wrong-mcp-token");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            mcpFilter.doFilter(req, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(i < LoginThrottle.FAILURE_THRESHOLD ? 401 : 429);
        }
        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest mcpBlockedReq1 = new MockHttpServletRequest("POST", "/mcp");
        mcpBlockedReq1.setServletPath("/mcp");
        mcpBlockedReq1.setRemoteAddr(mcpIp);
        mcpBlockedReq1.addHeader("Authorization", "Bearer " + mcpToken);
        MockHttpServletResponse mcpBlockedResp1 = new MockHttpServletResponse();
        mcpFilter.doFilter(mcpBlockedReq1, mcpBlockedResp1, new MockFilterChain());
        assertThat(mcpBlockedResp1.getStatus()).isEqualTo(429);
        long mcpRetry1 = Long.parseLong(mcpBlockedResp1.getHeader("Retry-After"));
        assertThat(mcpRetry1).isLessThanOrEqualTo(11L);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest mcpBlockedReq2 = new MockHttpServletRequest("POST", "/mcp");
        mcpBlockedReq2.setServletPath("/mcp");
        mcpBlockedReq2.setRemoteAddr(mcpIp);
        mcpBlockedReq2.addHeader("Authorization", "Bearer " + mcpToken);
        MockHttpServletResponse mcpBlockedResp2 = new MockHttpServletResponse();
        mcpFilter.doFilter(mcpBlockedReq2, mcpBlockedResp2, new MockFilterChain());
        assertThat(mcpBlockedResp2.getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(mcpBlockedResp2.getHeader("Retry-After"))).isLessThan(mcpRetry1);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest mcpOkReq = new MockHttpServletRequest("POST", "/mcp");
        mcpOkReq.setServletPath("/mcp");
        mcpOkReq.setRemoteAddr(mcpIp);
        mcpOkReq.addHeader("Authorization", "Bearer " + mcpToken);
        MockHttpServletResponse mcpOkResp = new MockHttpServletResponse();
        MockFilterChain mcpOkChain = new MockFilterChain();
        mcpFilter.doFilter(mcpOkReq, mcpOkResp, mcpOkChain);
        assertThat(mcpOkChain.getRequest()).isNotNull();
        assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(mcpIp).scoped("mcp"))).isZero();

        // 3. SessionProbeController.reauth: blocked retries do not extend lockout; valid admin token recovers after 15s
        org.springframework.beans.factory.ObjectProvider<LoginRefusalRecorder> recorderProvider = new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public LoginRefusalRecorder getIfAvailable() { return recorder; }
        };
        SessionProbeController probeController = new SessionProbeController(settings, sessionAdapter, null, throttleProvider, recorderProvider);
        MockHttpSession authedSession = new MockHttpSession();
        sessionAdapter.markAuthenticated(authedSession);
        var ownerAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            new AdminPrincipal.OwnerSession("token-owner"),
            null,
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
        );
        String reauthIp = "198.51.100.204";
        for (int i = 1; i <= LoginThrottle.FAILURE_THRESHOLD; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/reauth");
            req.setRemoteAddr(reauthIp);
            req.setSession(authedSession);
            req.setContentType("application/json");
            req.setContent("{\"token\":\"wrong\"}".getBytes(StandardCharsets.UTF_8));
            var resp = probeController.reauth(req, new MockHttpServletResponse(), ownerAuth);
            assertThat(resp.getStatusCode().value()).isEqualTo(i < LoginThrottle.FAILURE_THRESHOLD ? 401 : 429);
        }
        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest reauthBlocked1 = new MockHttpServletRequest("POST", "/api/session/reauth");
        reauthBlocked1.setRemoteAddr(reauthIp);
        reauthBlocked1.setSession(authedSession);
        reauthBlocked1.setContentType("application/json");
        reauthBlocked1.setContent(("{\"token\":\"" + adminToken + "\"}").getBytes(StandardCharsets.UTF_8));
        var reauthBlockedResp1 = probeController.reauth(reauthBlocked1, new MockHttpServletResponse(), ownerAuth);
        assertThat(reauthBlockedResp1.getStatusCode().value()).isEqualTo(429);
        long reauthRetry1 = Long.parseLong(reauthBlockedResp1.getHeaders().getFirst("Retry-After"));
        assertThat(reauthRetry1).isLessThanOrEqualTo(11L);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest reauthBlocked2 = new MockHttpServletRequest("POST", "/api/session/reauth");
        reauthBlocked2.setRemoteAddr(reauthIp);
        reauthBlocked2.setSession(authedSession);
        reauthBlocked2.setContentType("application/json");
        reauthBlocked2.setContent(("{\"token\":\"" + adminToken + "\"}").getBytes(StandardCharsets.UTF_8));
        var reauthBlockedResp2 = probeController.reauth(reauthBlocked2, new MockHttpServletResponse(), ownerAuth);
        assertThat(reauthBlockedResp2.getStatusCode().value()).isEqualTo(429);
        assertThat(Long.parseLong(reauthBlockedResp2.getHeaders().getFirst("Retry-After"))).isLessThan(reauthRetry1);

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletRequest reauthOkReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        reauthOkReq.setRemoteAddr(reauthIp);
        reauthOkReq.setSession(authedSession);
        reauthOkReq.setContentType("application/json");
        reauthOkReq.setContent(("{\"token\":\"" + adminToken + "\"}").getBytes(StandardCharsets.UTF_8));
        var reauthOkResp = probeController.reauth(reauthOkReq, new MockHttpServletResponse(), ownerAuth);
        assertThat(reauthOkResp.getStatusCode().value()).isEqualTo(200);
        assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(reauthIp).scoped("reauth"))).isZero();
    }
}
