package io.github.jaeseongs95.opermand.app.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenIssueRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.VerifyResult;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthCoreServicesTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0421")
    @Test
    void runtimePolicyEnforcesBoundsAndCrossFieldInvariant() {
        OAuthRuntimePolicy defaults = OAuthRuntimePolicy.defaults();
        assertThat(defaults.accessTokenTtl()).isEqualTo(Duration.ofSeconds(900));
        assertThat(defaults.refreshTokenTtl()).isEqualTo(Duration.ofSeconds(2_592_000));
        assertThat(defaults.dcrEnabled()).isFalse();

        // accessTokenTtl > refreshTokenTtl must fail
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(600),
            Duration.ofSeconds(300),
            Duration.ofSeconds(120),
            Duration.ofSeconds(300),
            false,
            100,
            Duration.ofSeconds(604_800)
        )).isInstanceOf(IllegalArgumentException.class);

        // out-of-bounds accessTokenTtl (< 60) must fail
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(30),
            Duration.ofSeconds(600),
            Duration.ofSeconds(120),
            Duration.ofSeconds(300),
            false,
            100,
            Duration.ofSeconds(604_800)
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0422")
    @Test
    void uriPolicyEnforcesHttpsLoopbackAndNoFragmentsOrUserinfo() {
        OAuthUriPolicy policy = new OAuthUriPolicy();
        policy.validateRedirectUriForRegistration("https://client.example/cb", OAuthRegistrationKind.DCR);
        policy.validateRedirectUriForRegistration("http://127.0.0.1:8080/cb", OAuthRegistrationKind.DCR);
        policy.validateRedirectUriForRegistration("http://[::1]:9000/cb", OAuthRegistrationKind.MANUAL);

        // Non-loopback http rejected
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("http://client.example/cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        // Fragment rejected
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://client.example/cb#frag", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        // Userinfo rejected
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://user@client.example/cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);

        // Loopback port flexibility (RFC 8252 §7.3)
        assertThat(policy.matchesRegisteredRedirectUri(
            "http://127.0.0.1:54321/cb",
            List.of("http://127.0.0.1:8080/cb"),
            OAuthRegistrationKind.MANUAL
        )).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri(
            "https://evil.example/cb",
            List.of("https://client.example/cb"),
            OAuthRegistrationKind.MANUAL
        )).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0423")
    @Test
    void pkceS256VerificationWorksAndRejectsTamperedVerifier() throws Exception {
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        assertThat(OAuthTokens.isValidPkceChallenge(challenge)).isTrue();
        assertThat(OAuthTokens.verifyPkceS256(verifier, challenge)).isTrue();
        assertThat(OAuthTokens.verifyPkceS256(verifier + "x", challenge)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0424")
    @Test
    void ed25519AccessTokenCodecSignsVerifiesAndDistinguishesExpiredValidSignature() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("ok_test_key_1");
        byte[] rawPub = kp.getPublic().getEncoded();
        String pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub);
        LoadedSigningKey key = new LoadedSigningKey(kid, kp.getPrivate(), kp.getPublic(), pubB64);
        OAuthKeyRingSnapshot ring = new OAuthKeyRingSnapshot(key, Map.of(kid.value(), key));

        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(JsonMapper.shared());
        Instant issuedAt = Instant.parse("2026-12-09T10:00:00Z");
        Instant expiresAt = issuedAt.plusSeconds(900);
        OAuthFamilyId familyId = OAuthFamilyId.random();
        String jwt = codec.sign(new AccessTokenIssueRequest(
            key,
            "https://mcp.example",
            "https://mcp.example/mcp",
            new AccessTokenSubject(new OwnerId("oauth:claude"), new OAuthClientId("oc_client_1"), familyId, Set.of(OAuthScope.MCP_TOOLS)),
            issuedAt,
            expiresAt
        ));

        VerifyResult valid = codec.verify(jwt, ring, "https://mcp.example", "https://mcp.example/mcp", issuedAt.plusSeconds(60), true);
        assertThat(valid).isInstanceOf(VerifyResult.Valid.class);
        VerifyResult.Valid v = (VerifyResult.Valid) valid;
        assertThat(v.claims().ownerId().value()).isEqualTo("oauth:claude");
        assertThat(v.claims().familyId()).isEqualTo(familyId);

        // Expired but valid signature -> ExpiredValidSignature (for throttle isolation!)
        VerifyResult expired = codec.verify(jwt, ring, "https://mcp.example", "https://mcp.example/mcp", expiresAt.plusSeconds(60), true);
        assertThat(expired).isInstanceOf(VerifyResult.ExpiredValidSignature.class);

        // Tampered payload -> Invalid
        String tampered = jwt.substring(0, jwt.length() - 3) + "AAA";
        VerifyResult invalid = codec.verify(tampered, ring, "https://mcp.example", "https://mcp.example/mcp", issuedAt.plusSeconds(60), true);
        assertThat(invalid).isInstanceOf(VerifyResult.Invalid.class);

        // Wrong audience -> Invalid
        VerifyResult wrongAud = codec.verify(jwt, ring, "https://mcp.example", "https://other.example/mcp", issuedAt.plusSeconds(60), true);
        assertThat(wrongAud).isInstanceOf(VerifyResult.Invalid.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0425")
    @Test
    void uriPolicyRejectsTraversalDoubleSlashBackslashAndNullGuards() {
        OAuthUriPolicy policy = new OAuthUriPolicy();
        assertThatThrownBy(() -> policy.originOf(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.originOf("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.hostOf(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.hostOf("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.hostOf("not a uri")).isInstanceOf(IllegalArgumentException.class);

        for (String bad : List.of(
            "https://client.example/a/../cb",
            "https://client.example/a/./cb",
            "https://client.example//cb",
            "https://client.example/a%2fb",
            "https://client.example/a%5cb",
            "https://client.example/a%2e%2e/b",
            "http://127.0.0.1:8080/a/../cb"
        )) {
            assertThatThrownBy(() -> policy.validateRedirectUriForRegistration(bad, OAuthRegistrationKind.MANUAL))
                .as("Should reject %s", bad)
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(policy.matchesRegisteredRedirectUri(bad, List.of("https://client.example/cb", "http://127.0.0.1/cb"), OAuthRegistrationKind.DCR))
                .as("Should not match %s", bad)
                .isFalse();
        }
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://mcp.example/mcp/../secret"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://mcp.example//mcp"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(policy.normalizeResourceUrl("HTTPS://MCP.Example:443/mcp/")).isEqualTo("https://mcp.example/mcp");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0426")
    @Test
    void uriPolicyAndSettingsSnapshotRejectHiddenAndInvalidUnicodeCharacters() {
        OAuthUriPolicy policy = new OAuthUriPolicy();
        OAuthRuntimePolicy runtimePolicy = new OAuthRuntimePolicy(
            Duration.ofSeconds(900), Duration.ofSeconds(3600), Duration.ofSeconds(120), Duration.ofSeconds(300),
            true, 32, Duration.ofSeconds(86_400), List.of("client.example")
        );
        List<String> hiddenTokens = List.of(
            "\u200B",
            "\u202E",
            "\uFEFF",
            Character.toString(0x3164),
            "\u034F",
            Character.toString(0xFFA0),
            "\uDB40\uDC20",
            "\uD800",
            "\n\r\t"
        );
        for (String token : hiddenTokens) {
            String redirect = "https://client.example/cb" + token;
            String resource = "https://mcp.example/" + token + "/mcp";
            String auth = "https://admin.example/" + token + "/oauth/authorize";

            assertThatThrownBy(() -> policy.validateRedirectUriForRegistration(redirect, OAuthRegistrationKind.MANUAL))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> policy.validateRedirectUriForRegistration(token, OAuthRegistrationKind.MANUAL))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(policy.matchesRegisteredRedirectUri(redirect, List.of("https://client.example/cb"), OAuthRegistrationKind.MANUAL))
                .isFalse();
            assertThat(policy.matchesRegisteredRedirectUri(redirect, List.of(redirect), OAuthRegistrationKind.MANUAL))
                .isFalse();
            assertThat(policy.isAllowedDcrRedirect(redirect, runtimePolicy)).isFalse();
            assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls(resource, "https://admin.example/oauth/authorize", "https://mcp.example/mcp", true, true))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls(token, "https://admin.example/oauth/authorize", "https://mcp.example/mcp", false, false))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("https://mcp.example/mcp", auth, "https://mcp.example/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants(token, "", ""))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> policy.normalizeResourceUrl(resource))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> policy.originOf(resource))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> policy.hostOf(resource))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(false, false, false, resource, "", ""))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(false, false, false, "", auth, ""))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(false, false, false, "", "", resource))
                .isInstanceOf(IllegalArgumentException.class);
            OAuthServerSettings.Snapshot clean = new OAuthServerSettings.Snapshot(false, false, false, "", "", "");
            assertThatThrownBy(() -> clean.withUrls(resource, "", ""))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
