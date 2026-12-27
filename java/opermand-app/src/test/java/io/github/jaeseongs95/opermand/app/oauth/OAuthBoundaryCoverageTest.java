package io.github.jaeseongs95.opermand.app.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.ReapPermission;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthBoundaryCoverageTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0408")
    @Test
    void uriPolicyValidatesAndMatchesAllEdgeCases() {
        OAuthUriPolicy policy = new OAuthUriPolicy();

        // Registration rejection cases
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration(null, OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("   ", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/" + "x".repeat(2000), OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/app/*", OAuthRegistrationKind.DCR))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("http://127.0.0.1/app/*", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("http://example.com/cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("myapp://cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://user@a.example/cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/cb#frag", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/../cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/./cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/a//b", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/a%2Fb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/a%5Cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/a%2Eb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        for (String badEncoded : List.of(
            "https://a.example/a/%3b/cb",
            "https://a.example/a%3Bb/cb",
            "https://a.example/a%00b/cb",
            "https://a.example/a%0Ab/cb",
            "https://a.example/a%7Fb/cb",
            "https://a.example/a%252fb/cb",
            "https://a.example/a%252Fb/cb",
            "https://a.example/a%255cb/cb",
            "https://a.example/a%252eb/cb",
            "https://a.example/a%253bb/cb",
            "https://a.example/a%2500b/cb",
            "https://a.example/a%25%32%66b/cb",
            "https://a.example/a" + "%25".repeat(17) + "2fb/cb",
            "http://127.0.0.1:/cb",
            "https://a.example:/cb",
            "http://[::1]:/cb",
            "http://127.0.0.1:080/cb",
            "http://127.0.0.1:0123/cb",
            "http://127.0.0.1:00001/cb",
            "https://a.example:0443/cb",
            "http://[::1]:0123/cb"
        )) {
            assertThatThrownBy(() -> policy.validateRedirectUriForRegistration(badEncoded, OAuthRegistrationKind.MANUAL))
                .as("rejected URI: %s", badEncoded)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("https://a.example:/mcp", "https://admin.example/oauth/authorize", "https://a.example:/mcp", true, true))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("https://a.example:0443/mcp", "https://admin.example/oauth/authorize", "https://a.example:0443/mcp", true, true))
            .isInstanceOf(IllegalArgumentException.class);
        policy.validateRedirectUriForRegistration("https://a.example/app/a%20b", OAuthRegistrationKind.MANUAL);
        policy.validateRedirectUriForRegistration("https://a.example/app/100%25done", OAuthRegistrationKind.MANUAL);
        policy.validateRedirectUriForRegistration("https://a.example/app/%c3%a9", OAuthRegistrationKind.MANUAL);
        policy.validateRedirectUriForRegistration("http://127.0.0.1:1/cb", OAuthRegistrationKind.DCR);
        policy.validateRedirectUriForRegistration("http://127.0.0.1:65535/cb", OAuthRegistrationKind.DCR);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/*", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://a.example/app?q=1/*", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("mailto:test@example.com", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("/relative/path", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https://bad host/cb", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.validateRedirectUriForRegistration("https:///no-host", OAuthRegistrationKind.MANUAL))
            .isInstanceOf(IllegalArgumentException.class);

        // Valid registrations
        policy.validateRedirectUriForRegistration("https://a.example/app/*", OAuthRegistrationKind.MANUAL);
        policy.validateRedirectUriForRegistration("http://127.0.0.1:8080/cb", OAuthRegistrationKind.DCR);
        policy.validateRedirectUriForRegistration("http://[::1]:8080/cb", OAuthRegistrationKind.DCR);
        policy.validateRedirectUriForRegistration("http://localhost/cb", OAuthRegistrationKind.DCR);

        // Matching edge cases
        assertThat(policy.matchesRegisteredRedirectUri(null, List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/cb", List.of(), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/cb", List.of("https://a.example/cb"), null)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("not a uri", List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/cb#f", List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://u@a.example/cb", List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/../cb", List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();

        // Wildcard matching
        List<String> wildcardList = List.of("https://a.example/app/*");
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/session1", wildcardList, OAuthRegistrationKind.MANUAL)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example:443/app/session1", wildcardList, OAuthRegistrationKind.MANUAL)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/session1", wildcardList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("http://a.example/app/session1", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/session1?x=1", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://b.example/app/session1", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example:8443/app/session1", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/a/b", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/a;b", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/other/x", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/x", List.of("http://a.example/app/*"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://allowed.example/cb/*", List.of("https://allowed.example/cb/*"), OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://allowed.example/*", List.of("https://allowed.example/*"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/x", List.of("https://a.example/*"), OAuthRegistrationKind.MANUAL)).isFalse();

        // Loopback dynamic port matching
        List<String> loopbackList = List.of("http://127.0.0.1/cb?mode=1", "not-a-uri");
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:54321/cb?mode=1", loopbackList, OAuthRegistrationKind.DCR)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:54321/cb?mode=2", loopbackList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("http://localhost:54321/cb?mode=1", loopbackList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://127.0.0.1:54321/cb?mode=1", loopbackList, OAuthRegistrationKind.DCR)).isFalse();

        // Resource URL, originOf, hostOf, isLoopbackHost
        assertThat(policy.normalizeResourceUrl("https://MCP.Example:443/mcp/")).isEqualTo("https://mcp.example/mcp");
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://MCP.Example:443/mcp///")).isInstanceOf(IllegalArgumentException.class);
        assertThat(policy.normalizeResourceUrl("https://mcp.example:8443/")).isEqualTo("https://mcp.example:8443");
        assertThat(policy.normalizeResourceUrl("http://[::1]:80/mcp")).isEqualTo("http://[::1]/mcp");
        assertThatThrownBy(() -> policy.normalizeResourceUrl(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("http://remote.example/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://mcp.example/mcp?q=1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://mcp.example/mcp#frag")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://u@mcp.example/mcp")).isInstanceOf(IllegalArgumentException.class);

        assertThat(policy.originOf("https://mcp.example:443/a")).isEqualTo("https://mcp.example");
        assertThat(policy.originOf("http://[::1]:8080/a")).isEqualTo("http://[::1]:8080");
        assertThatThrownBy(() -> policy.originOf("  ")).isInstanceOf(IllegalArgumentException.class);

        assertThat(policy.hostOf("http://[::1]:8080/a")).isEqualTo("::1");
        assertThat(policy.hostOf("https://mcp.example/a")).isEqualTo("mcp.example");
        assertThatThrownBy(() -> policy.hostOf(null)).isInstanceOf(IllegalArgumentException.class);

        assertThat(policy.isLoopbackHost(null)).isFalse();
        assertThat(policy.isLoopbackHost("::1")).isTrue();
        assertThat(policy.isLoopbackHost("[::1]")).isTrue();
        assertThat(policy.isLoopbackHost("LOCALHOST")).isTrue();
        assertThat(policy.isLoopbackHost("example.com")).isFalse();

        // Additional URI policy & PKCE helper boundaries
        assertThat(policy.matchesRegisteredRedirectUri("   ", List.of("https://a.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/cb", null, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri(
            "https://a.example/cb", java.util.Arrays.asList(null, "https://a.example/cb"), OAuthRegistrationKind.MANUAL
        )).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/.", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/..", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/a%2fb", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/a%5cb", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/a%2eb", wildcardList, OAuthRegistrationKind.MANUAL)).isFalse();
        for (String badTail : List.of(
            "https://a.example/app/a%3Bb",
            "https://a.example/app/a%00b",
            "https://a.example/app/a%252fb",
            "https://a.example/app/a%255cb",
            "https://a.example/app/a%252eb",
            "https://a.example/app/a%253bb",
            "https://a.example/app/a%25%32%66b"
        )) {
            assertThat(policy.matchesRegisteredRedirectUri(badTail, wildcardList, OAuthRegistrationKind.MANUAL))
                .as("rejected wildcard tail: %s", badTail)
                .isFalse();
        }
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/100%25done", wildcardList, OAuthRegistrationKind.MANUAL)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("https://a.example/app/%c3%a9", wildcardList, OAuthRegistrationKind.MANUAL)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:/cb", loopbackList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:0123/cb", loopbackList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:080/cb", loopbackList, OAuthRegistrationKind.DCR)).isFalse();
        assertThat(policy.matchesRegisteredRedirectUri("http://127.0.0.1:9000", List.of("http://127.0.0.1"), OAuthRegistrationKind.DCR)).isTrue();
        assertThat(policy.matchesRegisteredRedirectUri("http://remote.example:9000/cb", List.of("http://remote.example/cb"), OAuthRegistrationKind.MANUAL)).isFalse();
        assertThat(policy.normalizeResourceUrl("https://mcp.example")).isEqualTo("https://mcp.example");
        assertThatThrownBy(() -> policy.normalizeResourceUrl("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.normalizeResourceUrl("https://mcp.example/a\\b")).isInstanceOf(IllegalArgumentException.class);

        assertThat(OAuthTokens.sha256Hex(null)).isNull();
        assertThat(OAuthTokens.verifyPkceS256(null, "challenge")).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("a".repeat(43), null)).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("a".repeat(43), "invalid!challenge")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0409")
    @Test
    void oauthPrunerRespectsSettingsAndReapGateAndLogsNonEmptySummary(@TempDir Path tempDir) {
        Path unusedDir = tempDir.resolve("unused");
        OAuthServerSettings disabledSettings = new OAuthServerSettings(
            false, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", unusedDir
        );
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", unusedDir
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        AtomicInteger pruneCalls = new AtomicInteger();

        OAuthPruneService pruneService = pruneService(enabledSettings, keyRingHolder, pruneCalls);
        ReapGate allowedGate = new ReapGate(null, null) {
            @Override public ReapPermission permission() { return new ReapPermission.Allowed(); }
        };
        ReapGate deniedGate = new ReapGate(null, null) {
            @Override public ReapPermission permission() { return new ReapPermission.Suspended(ReapPermission.SuspendReason.MAINTENANCE); }
        };

        // 1. Disabled -> skipped
        new OAuthPruner(disabledSettings, policyHolder, pruneService, allowedGate).runScheduled();
        assertThat(pruneCalls.get()).isZero();

        // 2. ReapGate suspended -> skipped
        new OAuthPruner(enabledSettings, policyHolder, pruneService, deniedGate).runScheduled();
        assertThat(pruneCalls.get()).isZero();

        // 3. Enabled + allowed -> empty prune (no log branch)
        OAuthPruner pruner = new OAuthPruner(enabledSettings, policyHolder, pruneService, allowedGate);
        pruner.runScheduled();
        assertThat(pruneCalls.get()).isEqualTo(1);

        // 4. Enabled + allowed -> non-empty prune (logs summary)
        pruner.runScheduled();
        assertThat(pruneCalls.get()).isEqualTo(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0410")
    @Test
    void oauthAdminServiceCoversValidationErrorAndPersistenceBranches(@TempDir Path tempDir) {
        StubOAuthRepo repo = new StubOAuthRepo();
        OAuthServerSettings settings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", tempDir.resolve("unused")
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime runtime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        AuditLog audit = _ -> {};

        // Null provider -> persistedToEnv = false
        OAuthAdminService serviceNoPersist = new OAuthAdminService(runtime, repo, null, audit, noopTxManager());
        OAuthRuntimePolicy updated = new OAuthRuntimePolicy(
            Duration.ofSeconds(600), Duration.ofSeconds(3600), Duration.ofSeconds(90),
            Duration.ofSeconds(180), true, 10, Duration.ofSeconds(7200)
        );
        assertThat(serviceNoPersist.updateRuntimePolicy(updated, "owner")).isFalse();
        assertThat(policyHolder.current()).isEqualTo(updated);

        // Provider returning true -> persistedToEnv = true
        ObjectProvider<OAuthPolicyPersistencePort> provider = new SimpleProvider<>(_ -> true);
        OAuthAdminService service = new OAuthAdminService(runtime, repo, provider, audit, noopTxManager());
        assertThat(service.updateRuntimePolicy(updated, "owner")).isTrue();

        // Validation errors
        assertThatThrownBy(() -> service.registerManualClient(" ", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.registerManualClient("a".repeat(201), List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.registerManualClient("Valid", List.of(), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.registerManualClient("Valid", null, OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);

        // Public + confidential registration, list, update, revoke, not-found errors
        OAuthAdminService.RegisteredClient pub = service.registerManualClient("Pub", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner");
        assertThat(pub.oneTimeClientSecret()).isNull();
        OAuthAdminService.RegisteredClient conf = service.registerManualClient("Conf", List.of("https://b.example/cb"), OAuthClientAuthMethod.CLIENT_SECRET_POST, "owner");
        assertThat(conf.oneTimeClientSecret()).startsWith("ocs_");
        assertThat(service.listClients()).hasSize(2);

        ClientRow edited = service.updateManualClient(pub.client().clientId(), "Pub Edited", List.of("https://a.example/cb2"), "owner");
        assertThat(edited.clientName()).isEqualTo("Pub Edited");
        assertThatThrownBy(() -> service.updateManualClient(new OAuthClientId("oc_missing_1"), "X", List.of("https://a.example/cb"), "owner"))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(service.revokeClient(pub.client().clientId(), "owner")).isZero();
        assertThatThrownBy(() -> service.revokeClient(new OAuthClientId("oc_missing_1"), "owner"))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(service.listActiveConnections()).isEmpty();
        assertThatThrownBy(() -> service.revokeConnection(OAuthFamilyId.random(), "owner"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0411")
    @Test
    void posixPrivateStorageValidatesOwnerOnlyModesUidMismatchAndFallback(@TempDir Path tempDir) throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("privdir"));
        Path file = Files.writeString(dir.resolve("key.ed25519"), "secret");

        var mode = new java.util.concurrent.atomic.AtomicReference<>(PosixFilePermissions.fromString("rwx------"));
        PosixPrivateStorage simulatedPosix = new PosixPrivateStorage(_ -> mode.get(), _ -> 1000, _ -> 1000);
        simulatedPosix.verifyOwnerOnlyDirectory(dir);
        assertThatThrownBy(() -> simulatedPosix.verifyOwnerOnlyDirectory(file)).isInstanceOf(UnsafeStorageException.class);

        mode.set(PosixFilePermissions.fromString("rwxr-x---"));
        assertThatThrownBy(() -> simulatedPosix.verifyOwnerOnlyDirectory(dir)).isInstanceOf(UnsafeStorageException.class);

        mode.set(PosixFilePermissions.fromString("rw-------"));
        simulatedPosix.verifyOwnerOnly(file);

        mode.set(PosixFilePermissions.fromString("rw-r-----"));
        assertThatThrownBy(() -> simulatedPosix.verifyOwnerOnly(file)).isInstanceOf(UnsafeStorageException.class);

        // UID mismatch via UidReader must fail across both POSIX and Windows hosts
        PosixPrivateStorage mismatchedUidStorage = new PosixPrivateStorage(
            _ -> PosixFilePermissions.fromString("rw-------"),
            _ -> -99999,
            _ -> 1000
        );
        assertThatThrownBy(() -> mismatchedUidStorage.verifyOwnerOnly(file)).isInstanceOf(UnsafeStorageException.class);

        // UnsupportedOperationException from UidReader falls back to owner-name match (succeeds for own file on any OS)
        PosixPrivateStorage fallbackStorage = new PosixPrivateStorage(
            _ -> PosixFilePermissions.fromString("rw-------"),
            _ -> { throw new UnsupportedOperationException("no unix:uid"); }
        );
        fallbackStorage.verifyOwnerOnly(file);

        // Native store rule verification on the current host filesystem (POSIX or Windows NTFS ACL)
        var store = Files.getFileStore(tempDir);
        PosixPrivateStorage nativePosix = new PosixPrivateStorage();
        if (nativePosix.supports(store)) {
            Path nativeDir = tempDir.resolve("native-posix");
            nativePosix.createFolder(nativeDir);
            nativePosix.verifyOwnerOnlyDirectory(nativeDir);
            Path nativeFile = Files.writeString(nativeDir.resolve("native.ed25519"), "secret");
            Files.setPosixFilePermissions(nativeFile, PosixFilePermissions.fromString("rw-------"));
            nativePosix.verifyOwnerOnly(nativeFile);
        } else {
            var nativeAcl = new io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage();
            if (nativeAcl.supports(store)) {
                Path nativeDir = tempDir.resolve("native-acl");
                nativeAcl.createFolder(nativeDir);
                nativeAcl.verifyOwnerOnlyDirectory(nativeDir);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0412")
    @Test
    void accessTokenCodecValidatesMalformedHeadersSignaturesTimestampsAndSubjectClaims() throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.shared();
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(mapper);
        KeyPair kp1 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair kp2 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid1 = new OAuthKeyId("k_codec_1");
        LoadedSigningKey key1 = toLoadedKey(kid1, kp1);
        OAuthKeyRingSnapshot ring = new OAuthKeyRingSnapshot(key1, Map.of(kid1.value(), key1));
        String iss = "https://mcp.example";
        String aud = "https://mcp.example/mcp";

        // Malformed JWT inputs including base64url("null") JSON null header/payload segments
        for (String bad : java.util.Arrays.asList(
            null, "   ", "x".repeat(8200), "only.two", ".b.c", "a..c", "a.b.", "%%%bad%%%.%%%bad%%%.%%%bad%%%",
            "bnVsbA.bnVsbA.AAAA", "bnVsbA.e30.AAAA", "e30.bnVsbA.AAAA"
        )) {
            var res = codec.verify(bad, ring, iss, aud, T0, true);
            assertThat(res).isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("malformed_jwt"));
        }

        // Helper to craft signed custom header/payload JWTs
        java.util.function.BiFunction<Map<String, Object>, Map<String, Object>, String> signCustom = (hdr, pay) -> {
            try {
                var enc = Base64.getUrlEncoder().withoutPadding();
                String in = enc.encodeToString(mapper.writeValueAsBytes(hdr)) + "." + enc.encodeToString(mapper.writeValueAsBytes(pay));
                var sig = java.security.Signature.getInstance("Ed25519");
                sig.initSign(kp1.getPrivate());
                sig.update(in.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                return in + "." + enc.encodeToString(sig.sign());
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        };

        Map<String, Object> basePay = Map.of(
            "iss", iss, "aud", aud, "sub", "oauth:u1", "fam", OAuthFamilyId.random().value(),
            "client_id", "oc_client_1234", "jti", "j1", "scope", "mcp:tools",
            "iat", T0.getEpochSecond(), "nbf", T0.getEpochSecond(), "exp", T0.plusSeconds(300).getEpochSecond()
        );

        // Header & signature rejections
        assertThat(codec.verify(signCustom.apply(Map.of("alg", "HS256", "typ", "at+jwt", "kid", kid1.value()), basePay), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_header"));
        assertThat(codec.verify(signCustom.apply(Map.of("alg", "EdDSA", "typ", "JWT", "kid", kid1.value()), basePay), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_header"));
        assertThat(codec.verify(signCustom.apply(Map.of("alg", "EdDSA", "typ", "at+jwt"), basePay), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("missing_kid"));
        assertThat(codec.verify(signCustom.apply(Map.of("alg", "EdDSA", "typ", "at+jwt", "kid", "k_unknown"), basePay), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("unknown_kid"));

        // Signature mismatch using kp2 public key in ring
        LoadedSigningKey wrongPub = toLoadedKey(kid1, kp2);
        OAuthKeyRingSnapshot wrongRing = new OAuthKeyRingSnapshot(wrongPub, Map.of(kid1.value(), wrongPub));
        String validSigned = signCustom.apply(Map.of("alg", "EdDSA", "typ", "at+jwt", "kid", kid1.value()), basePay);
        assertThat(codec.verify(validSigned, wrongRing, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_signature"));

        // Payload claim rejections: iss/aud, missing time claims, future nbf, expired, missing subject claims, invalid claim shape, scope check
        Map<String, Object> validHdr = Map.of("alg", "EdDSA", "typ", "at+jwt", "kid", kid1.value());
        assertThat(codec.verify(validSigned, ring, "https://other.example", aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_iss_or_aud"));
        assertThat(codec.verify(validSigned, ring, iss, "https://other.example/mcp", T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_iss_or_aud"));

        for (String timeKey : List.of("exp", "nbf", "iat")) {
            var missingTime = new java.util.LinkedHashMap<>(basePay);
            missingTime.remove(timeKey);
            assertThat(codec.verify(signCustom.apply(validHdr, missingTime), ring, iss, aud, T0, true))
                .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("missing_time_claims"));
        }

        var futureNbf = new java.util.LinkedHashMap<>(basePay);
        futureNbf.put("nbf", T0.plusSeconds(60).getEpochSecond());
        assertThat(codec.verify(signCustom.apply(validHdr, futureNbf), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("not_yet_valid"));

        assertThat(codec.verify(validSigned, ring, iss, aud, T0.plusSeconds(600), true))
            .isInstanceOf(OAuthAccessTokenCodec.VerifyResult.ExpiredValidSignature.class);

        for (String subKey : List.of("sub", "fam", "client_id", "jti")) {
            var missingSub = new java.util.LinkedHashMap<>(basePay);
            missingSub.put(subKey, "   ");
            assertThat(codec.verify(signCustom.apply(validHdr, missingSub), ring, iss, aud, T0, true))
                .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("missing_claims"));
        }

        var badOwner = new java.util.LinkedHashMap<>(basePay);
        badOwner.put("sub", "not-oauth-prefixed");
        assertThat(codec.verify(signCustom.apply(validHdr, badOwner), ring, iss, aud, T0, true))
            .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_claim_shape"));

        var noMcpScope = new java.util.LinkedHashMap<>(basePay);
        noMcpScope.put("scope", "offline_access");
        assertThat(codec.verify(signCustom.apply(validHdr, noMcpScope), ring, iss, aud, T0, true))
            .isInstanceOf(OAuthAccessTokenCodec.VerifyResult.InsufficientScope.class);
        assertThat(codec.verify(signCustom.apply(validHdr, noMcpScope), ring, iss, aud, T0, false))
            .isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Valid.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0413")
    @Test
    void tokenConsentBootstrapKeyAdminAndPruneServicesCoverFailureReplayReuseAndBatchBoundaries(@TempDir Path tempDir) throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.shared();
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(mapper);
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthRuntimePolicy policy = new OAuthRuntimePolicy(
            Duration.ofSeconds(300), Duration.ofSeconds(3600), Duration.ofSeconds(60),
            Duration.ofSeconds(300), true, 2, Duration.ofSeconds(3600)
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(policy);
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();

        // 1. Disabled OAuth settings short-circuit token, DCR, revoke, consent, and bootstrap
        OAuthServerSettings disabledSettings = OAuthServerSettings.disabled();
        OAuthServerRuntime disabledRuntime = new OAuthServerRuntime(disabledSettings, policyHolder, keyRingHolder, uriPolicy, FIXED_CLOCK, new SecureRandom());
        StubOAuthRepo stubRepo = new StubOAuthRepo();
        OAuthTokenService disabledTokenSvc = new OAuthTokenService(disabledRuntime, stubRepo, codec, _ -> {}, noopTxManager());
        assertThat(disabledTokenSvc.registerDcrClient("C", List.of("http://127.0.0.1/cb"), "none"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.TEMPORARILY_UNAVAILABLE));
        assertThat(disabledTokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "u", "v", null, null, "oc_1", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(disabledTokenSvc.revokeToken("tok", "oc_1", null, OAuthClientAuthMethod.NONE)).isFalse();

        OAuthConsentService disabledConsent = new OAuthConsentService(disabledRuntime, stubRepo, _ -> {}, noopTxManager());
        assertThat(disabledConsent.createHandoff(new OAuthConsentService.AuthorizeRequest("oc_1", "http://127.0.0.1/cb", "code", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "S256", "https://mcp.example/mcp", "mcp:tools", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.TEMPORARILY_UNAVAILABLE));
        assertThat(disabledConsent.hasPendingHandoff("cookie")).isFalse();
        assertThat(disabledConsent.currentConsent("cookie")).isEmpty();
        assertThat(disabledConsent.decideConsent("cookie", disabledConsent.pendingConsentId("cookie").orElse("no-pending-consent"), true, null, "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));

        // 2. Enabled OAuth runtime with full in-memory repository for replay, reuse, revocation, and validation boundaries
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", tempDir.resolve("keys")
        );
        OAuthServerRuntime runtime = new OAuthServerRuntime(enabledSettings, policyHolder, keyRingHolder, uriPolicy, FIXED_CLOCK, new SecureRandom());
        OAuthServicesFlowTestRepo fullRepo = new OAuthServicesFlowTestRepo();
        AuditLog throwingAudit = _ -> { throw new AuditFailedException("audit sink down"); };
        OAuthTokenService tokenSvc = new OAuthTokenService(runtime, fullRepo, codec, throwingAudit, noopTxManager());
        OAuthConsentService consentSvc = new OAuthConsentService(runtime, fullRepo, _ -> {}, noopTxManager());

        // Empty keyRing -> TEMPORARILY_UNAVAILABLE on token exchange preconditions
        var reg1 = (OAuthTokenService.DcrResult.Registered) tokenSvc.registerDcrClient("   ", List.of("http://127.0.0.1/cb?mode=dev"), null);
        assertThat(reg1.clientId()).startsWith("oc_");
        var noKeyRes = (OAuthTokenService.TokenExchangeResult.Rejected) tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", "code1", "http://127.0.0.1/cb?mode=dev", "verifier123456789012345678901234567890123456",
            null, "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE
        ));
        assertThat(noKeyRes.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.TEMPORARILY_UNAVAILABLE);

        // Publish active key
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("k_bound_1");
        LoadedSigningKey activeKey = toLoadedKey(kid, kp);
        keyRingHolder.publish(new OAuthKeyRingSnapshot(activeKey, Map.of(kid.value(), activeKey)));

        // DCR rejections: confidential auth method, >10 URIs, >200-char name, max DCR clients reached
        assertThat(tokenSvc.registerDcrClient("C", List.of("http://127.0.0.1/cb"), "client_secret_post"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT_METADATA));
        assertThat(tokenSvc.registerDcrClient("C", java.util.Collections.nCopies(11, "http://127.0.0.1/cb"), "none"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REDIRECT_URI));
        assertThat(tokenSvc.registerDcrClient("n".repeat(205), List.of("http://127.0.0.1/cb"), "none"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT_METADATA));
        tokenSvc.registerDcrClient("SecondDcr", List.of("http://127.0.0.1/cb2"), "none");
        assertThat(tokenSvc.registerDcrClient("ThirdExceedsCap2", List.of("http://127.0.0.1/cb3"), "none"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.TEMPORARILY_UNAVAILABLE));

        // Consent validation rejections
        String verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
        );
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "token", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "plain", "https://mcp.example/mcp", "mcp:tools", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s".repeat(1001))))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest("bad id", "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "not a url", "mcp:tools", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_TARGET));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "offline_access", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_SCOPE));
        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "unknown:scope", "s")))
            .isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_SCOPE));

        // Consent deny flow with existing query parameter in redirect_uri uses '&' separator
        var denyHandoff = (OAuthConsentService.HandoffResult.Created) consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", null, "st-deny"
        ));
        var deniedRedirect = (OAuthConsentService.ConsentDecisionResult.Redirect) consentSvc.decideConsent(denyHandoff.rawHandoffToken(), consentSvc.pendingConsentId(denyHandoff.rawHandoffToken()).orElse("no-pending-consent"), false, null, "owner");
        assertThat(deniedRedirect.redirectUrl()).contains("?mode=dev&error=access_denied&state=st-deny");

        // Consent approve without offline_access -> issues JWT without refresh token; replaying code revokes family!
        var okHandoff = (OAuthConsentService.HandoffResult.Created) consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", null
        ));
        var approvedRedirect = (OAuthConsentService.ConsentDecisionResult.Redirect) consentSvc.decideConsent(okHandoff.rawHandoffToken(), consentSvc.pendingConsentId(okHandoff.rawHandoffToken()).orElse("no-pending-consent"), true, null, "owner");
        String codeNoOffline = approvedRedirect.redirectUrl().split("code=")[1];

        OAuthTokenService.TokenRequest noOfflineReq = new OAuthTokenService.TokenRequest(
            "authorization_code", codeNoOffline, "http://127.0.0.1/cb?mode=dev", verifier, null, "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE
        );
        var issuedNoOffline = (OAuthTokenService.TokenExchangeResult.Issued) tokenSvc.exchangeToken(noOfflineReq);
        assertThat(issuedNoOffline.refreshToken()).isNull();

        // Replay the same authorization code -> rejected with INVALID_GRANT and revokes the issued token family (CODE_REPLAY)
        var replayRes = (OAuthTokenService.TokenExchangeResult.Rejected) tokenSvc.exchangeToken(noOfflineReq);
        assertThat(replayRes.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT);
        assertThat(fullRepo.families.values()).allMatch(f -> f.revocationReason() == OAuthRevocationReason.CODE_REPLAY);

        // Full offline_access flow -> refresh rotation -> refresh token REUSE_DETECTED + RFC 7009 JWT access-token revocation
        var offHandoff = (OAuthConsentService.HandoffResult.Created) consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools offline_access", "s"
        ));
        String codeOff = ((OAuthConsentService.ConsentDecisionResult.Redirect) consentSvc.decideConsent(offHandoff.rawHandoffToken(), consentSvc.pendingConsentId(offHandoff.rawHandoffToken()).orElse("no-pending-consent"), true, "oauth:bob", "owner"))
            .redirectUrl().split("code=")[1].split("&")[0];
        var issuedOff = (OAuthTokenService.TokenExchangeResult.Issued) tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", codeOff, "http://127.0.0.1/cb?mode=dev", verifier, null, "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE
        ));
        assertThat(issuedOff.refreshToken()).startsWith("ort_");

        // Rotate refresh token once -> succeeds; presenting old refresh token again -> revokes family with REUSE_DETECTED
        OAuthTokenService.TokenRequest refreshReq = new OAuthTokenService.TokenRequest(
            "refresh_token", null, null, null, issuedOff.refreshToken(), "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE
        );
        var rotated = (OAuthTokenService.TokenExchangeResult.Issued) tokenSvc.exchangeToken(refreshReq);
        assertThat(rotated.refreshToken()).isNotEqualTo(issuedOff.refreshToken());

        var reused = (OAuthTokenService.TokenExchangeResult.Rejected) tokenSvc.exchangeToken(refreshReq);
        assertThat(reused.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT);
        assertThat(fullRepo.families.values())
            .anyMatch(f -> f.revocationReason() == OAuthRevocationReason.REUSE_DETECTED && f.revokedAt() != null);

        // Token exchange validation errors (blank fields, bad resource, malformed client_id, public client presenting secret)
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "", "u", "v", null, "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "  ", "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_x", "  ", reg1.clientId(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_TARGET));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_x", "not a url", reg1.clientId(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_TARGET));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_x", "https://mcp.example/mcp", "bad client id", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_x", "https://mcp.example/mcp", reg1.clientId(), "unexpected-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));

        // RFC 7009 revokeToken: blank client_id, blank token, and JWT access-token revocation
        assertThat(tokenSvc.revokeToken("tok", "  ", null, OAuthClientAuthMethod.NONE)).isFalse();
        assertThat(tokenSvc.revokeToken("   ", reg1.clientId(), null, OAuthClientAuthMethod.NONE)).isTrue();

        var jwtHandoff = (OAuthConsentService.HandoffResult.Created) consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            reg1.clientId(), "http://127.0.0.1/cb?mode=dev", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s"
        ));
        String jwtCode = ((OAuthConsentService.ConsentDecisionResult.Redirect) consentSvc.decideConsent(jwtHandoff.rawHandoffToken(), consentSvc.pendingConsentId(jwtHandoff.rawHandoffToken()).orElse("no-pending-consent"), true, "oauth:carol", "owner"))
            .redirectUrl().split("code=")[1].split("&")[0];
        var jwtIssued = (OAuthTokenService.TokenExchangeResult.Issued) tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", jwtCode, "http://127.0.0.1/cb?mode=dev", verifier, null, "https://mcp.example/mcp", reg1.clientId(), null, OAuthClientAuthMethod.NONE
        ));
        assertThat(tokenSvc.revokeToken(jwtIssued.accessToken(), reg1.clientId(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(fullRepo.families.values())
            .anyMatch(f -> f.revocationReason() == OAuthRevocationReason.TOKEN_REVOKED && f.revokedAt() != null);
        assertThat(tokenSvc.revokeToken("malformed.jwt.token", reg1.clientId(), null, OAuthClientAuthMethod.NONE)).isTrue();

        // 3. OAuthKeyBootstrapService & OAuthKeyAdminService & OAuthPruneService boundary cases
        Map<String, LoadedSigningKey> diskKeys = new ConcurrentHashMap<>();
        OAuthSigningKeyStore memKeyStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.copyOf(diskKeys); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId id) {
                try {
                    LoadedSigningKey k = toLoadedKey(id, KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
                    diskKeys.put(id.value(), k);
                    return k;
                } catch (java.security.GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId id) {
                diskKeys.remove(id.value());
                throw new UncheckedIOException(new IOException("simulated delete warning"));
            }
        };

        // Active key in DB but missing on disk -> fail closed with IllegalStateException
        SigningKeyRow activeKeyRow = new SigningKeyRow(kid, activeKey.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, T0, null, null);
        fullRepo.keys.put(kid, activeKeyRow);
        OAuthKeyBootstrapService bootstrap = new OAuthKeyBootstrapService(enabledSettings, memKeyStore, fullRepo, keyRingHolder, noopTxManager(), FIXED_CLOCK, new SecureRandom());
        assertThatThrownBy(bootstrap::run).isInstanceOf(IllegalStateException.class);

        // Public key mismatch between DB and disk -> fail closed with IllegalStateException
        diskKeys.put(kid.value(), activeKey);
        fullRepo.keys.put(kid, new SigningKeyRow(kid, "different_public_key_b64url_value_1234567890", OAuthKeyState.ACTIVE, T0, null, null));
        assertThatThrownBy(bootstrap::run).isInstanceOf(IllegalStateException.class);

        // Fix DB row -> bootstrap succeeds; OAuthKeyAdminService force-retires ACTIVE key (generating replacement & catching delete/audit exceptions)
        fullRepo.keys.put(kid, activeKeyRow);
        bootstrap.run();
        OAuthKeyAdminService keyAdmin = new OAuthKeyAdminService(enabledSettings, memKeyStore, fullRepo, bootstrap, throwingAudit, noopTxManager(), FIXED_CLOCK);
        SigningKeyRow forceRetired = keyAdmin.forceRetireKey(kid, "owner");
        assertThat(forceRetired.state()).isEqualTo(OAuthKeyState.RETIRED);
        assertThat(keyRingHolder.current().activeKey()).isPresent();
        OAuthKeyId replacementKid = keyRingHolder.current().activeKey().orElseThrow().keyId();
        assertThat(replacementKid).isNotEqualTo(kid);
        assertThat(diskKeys).containsKey(replacementKid.value());

        // Null keyDirectory on OAuthKeyAdminService -> throws IllegalStateException
        OAuthServerSettings noDirSettings = new OAuthServerSettings(true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", null);
        OAuthKeyAdminService noDirAdmin = new OAuthKeyAdminService(noDirSettings, memKeyStore, fullRepo, bootstrap, _ -> {}, noopTxManager(), FIXED_CLOCK);
        assertThatThrownBy(() -> noDirAdmin.retireKey(kid, "owner")).isInstanceOf(IllegalStateException.class);

        // OAuthPruneService: retires VERIFY_ONLY keys, handles delete failure warning, loops >500 batch, and skips concurrent DCR FK conflict
        OAuthKeyId verifyKid = bootstrap.generateKeyId();
        LoadedSigningKey verifyLoaded = memKeyStore.generateAndSaveKey(tempDir, verifyKid);
        fullRepo.keys.put(verifyKid, new SigningKeyRow(verifyLoaded.keyId(), verifyLoaded.rawPublicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, T0.minusSeconds(7200), T0.minusSeconds(7200), null));

        OAuthRepository batchPruneRepo = batchPruneRepo(verifyKid, fullRepo);
        OAuthPruneService pruneSvc = new OAuthPruneService(batchPruneRepo, enabledSettings, memKeyStore, bootstrap, noopTxManager(), FIXED_CLOCK);
        OAuthPruneService.PruneSummary summary = pruneSvc.pruneOnce(policy);
        assertThat(summary.retiredKeys()).isEqualTo(1);
        assertThat(summary.deletedUnusedDcrClients()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0414")
    @Test
    void tokenConsentKeyAdminAndPruneEdgeInvariantsCoverMismatchesRacesAndMultiBatchLoops(@TempDir Path tempDir) throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.shared();
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(mapper);
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthRuntimePolicy policy = OAuthRuntimePolicy.defaults();
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(policy);
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("k_edge_1");
        LoadedSigningKey activeKey = toLoadedKey(kid, kp);
        keyRingHolder.publish(new OAuthKeyRingSnapshot(activeKey, Map.of(kid.value(), activeKey)));

        OAuthServerSettings settings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", tempDir.resolve("edge-keys")
        );
        OAuthServerRuntime runtime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, uriPolicy, FIXED_CLOCK, new SecureRandom());
        OAuthServicesFlowTestRepo repo = new OAuthServicesFlowTestRepo();
        OAuthTokenService tokenSvc = new OAuthTokenService(runtime, repo, codec, _ -> {}, noopTxManager());
        OAuthConsentService consentSvc = new OAuthConsentService(runtime, repo, _ -> {}, noopTxManager());

        // 1. Register two clients (one public, one confidential, plus one revoked)
        OAuthClientId clientA = new OAuthClientId("oc_-dash_client_a_" + "x".repeat(28));
        OAuthClientId clientB = new OAuthClientId("oc_confidential_b1");
        OAuthClientId clientRev = new OAuthClientId("oc_revoked_client1");
        repo.insertClient(new ClientRow(clientA, null, "Client A", List.of("http://127.0.0.1/a"), OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.NONE, T0, "owner", null, null, null));
        repo.insertClient(new ClientRow(clientB, OAuthTokens.sha256Hex("secret-b"), "Client B", List.of("http://127.0.0.1/b"), OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.CLIENT_SECRET_POST, T0, "owner", null, null, null));
        repo.insertClient(new ClientRow(clientRev, null, "Revoked", List.of("http://127.0.0.1/r"), OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.NONE, T0, "owner", T0, "owner", null));

        // DCR null/empty URIs and null element in redirectUris
        policyHolder.update(new OAuthRuntimePolicy(
            policy.accessTokenTtl(), policy.refreshTokenTtl(), policy.authCodeTtl(), policy.handoffTtl(),
            true, policy.dcrMaxClients(), policy.pruneRetention(), policy.dcrRedirectHosts()
        ));
        try {
            assertThat(tokenSvc.registerDcrClient("X", null, "none"))
                .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REDIRECT_URI));
            assertThat(tokenSvc.registerDcrClient("X", java.util.Collections.singletonList(null), "none"))
                .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REDIRECT_URI));
        } finally {
            policyHolder.update(policy);
        }

        // Missing individual auth_code fields & confidential client auth mismatches
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "", "v", null, "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "u", "", null, "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "u", "v", null, "https://mcp.example/mcp", "", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_1", "https://mcp.example/mcp", "", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));

        // Revoked / missing / wrong-method client authentication
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "http://127.0.0.1/r", "v", null, "https://mcp.example/mcp", clientRev.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "http://127.0.0.1/r", "v", null, "https://mcp.example/mcp", "oc_unknown_client1", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "http://127.0.0.1/b", "v", null, "https://mcp.example/mcp", clientB.value(), "secret-b", OAuthClientAuthMethod.CLIENT_SECRET_BASIC)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c", "http://127.0.0.1/b", "v", null, "https://mcp.example/mcp", clientB.value(), "  ", OAuthClientAuthMethod.CLIENT_SECRET_POST)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT));

        // 2. matchesAuthCodeBinding individual failure branches
        String verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
        );
        // Unknown code
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "unknown-code", "http://127.0.0.1/a", verifier, null, "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));

        // Insert custom AuthCodeRows to test clientId, redirectUri, resourceUri, PKCE, ownerId, approvedBy mismatches
        java.util.function.BiConsumer<String, AuthCodeRow> putCode = (_, row) -> repo.codes.put(row.id(), row);
        putCode.accept("c_wrong_client", new AuthCodeRow(OAuthAuthCodeId.random(), "h1", OAuthTokens.sha256Hex("c_wrong_client"), clientB, "oauth:u", "owner", "http://127.0.0.1/a", null, challenge, "https://mcp.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));
        putCode.accept("c_wrong_redir", new AuthCodeRow(OAuthAuthCodeId.random(), "h2", OAuthTokens.sha256Hex("c_wrong_redir"), clientA, "oauth:u", "owner", "http://127.0.0.1/other", null, challenge, "https://mcp.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));
        putCode.accept("c_wrong_res", new AuthCodeRow(OAuthAuthCodeId.random(), "h3", OAuthTokens.sha256Hex("c_wrong_res"), clientA, "oauth:u", "owner", "http://127.0.0.1/a", null, challenge, "https://other.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));
        putCode.accept("c_no_owner", new AuthCodeRow(OAuthAuthCodeId.random(), "h4", OAuthTokens.sha256Hex("c_no_owner"), clientA, null, "owner", "http://127.0.0.1/a", null, challenge, "https://mcp.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));
        putCode.accept("c_no_approver", new AuthCodeRow(OAuthAuthCodeId.random(), "h5", OAuthTokens.sha256Hex("c_no_approver"), clientA, "oauth:u", null, "http://127.0.0.1/a", null, challenge, "https://mcp.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));

        for (String c : List.of("c_wrong_client", "c_wrong_redir", "c_wrong_res", "c_no_owner", "c_no_approver")) {
            assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", c, "http://127.0.0.1/a", verifier, null, "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
                .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));
        }
        // Wrong PKCE verifier
        putCode.accept("c_bad_pkce", new AuthCodeRow(OAuthAuthCodeId.random(), "h6", OAuthTokens.sha256Hex("c_bad_pkce"), clientA, "oauth:u", "owner", "http://127.0.0.1/a", null, challenge, "https://mcp.example/mcp", "mcp:tools", T0, T0.plusSeconds(60), T0, T0.plusSeconds(60), null, null));
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("authorization_code", "c_bad_pkce", "http://127.0.0.1/a", "wrong-verifier-123456789012345678901234567890123", null, "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));

        // 3. Refresh token rotation & reuse edge branches (unknown refresh token, wrong-client refresh token, wrong-resource family, cross-client revoke)
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_nonexistent", "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));

        OAuthFamilyId famWrongClient = OAuthFamilyId.random();
        repo.insertTokenFamily(new TokenFamilyRow(famWrongClient, clientB, "oauth:u", "https://mcp.example/mcp", "mcp:tools offline_access", "owner", T0, null, T0.plusSeconds(3600), null, null, null));
        repo.insertRefreshToken(new RefreshTokenRow(OAuthTokens.sha256Hex("ort_belong_b"), famWrongClient, T0, null));
        // Client A attempts to rotate Client B's active refresh token -> rejected & rolled back
        assertThat(tokenSvc.exchangeToken(new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_belong_b", "https://mcp.example/mcp", clientA.value(), null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));

        // Client A attempts to revoke Client B's refresh token and JWT -> returns true per RFC 7009 without revoking Client B's family!
        assertThat(tokenSvc.revokeToken("ort_belong_b", clientA.value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        String jwtB = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            activeKey, "https://mcp.example", "https://mcp.example/mcp",
            new OAuthAccessTokenCodec.AccessTokenSubject(new io.github.jaeseongs95.opermand.domain.id.OwnerId("oauth:u"), clientB, famWrongClient, java.util.Set.of(io.github.jaeseongs95.opermand.domain.oauth.OAuthScope.MCP_TOOLS)),
            T0, T0.plusSeconds(300)
        ));
        assertThat(tokenSvc.revokeToken(jwtB, clientA.value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(repo.findTokenFamily(famWrongClient).orElseThrow().revokedAt()).isNull();

        // 4. Consent edge branches: suggestOwnerId leading dash, revoked client during createHandoff/currentConsent/decideConsent, and MAX_PENDING_HANDOFFS cap
        var handoffA = (OAuthConsentService.HandoffResult.Created) consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            clientA.value(), "http://127.0.0.1/a", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", ""
        ));
        var summaryA = consentSvc.currentConsent(handoffA.rawHandoffToken()).orElseThrow();
        assertThat(summaryA.suggestedOwnerId()).startsWith("oauth:c-dash");

        assertThat(consentSvc.createHandoff(new OAuthConsentService.AuthorizeRequest(
            clientRev.value(), "http://127.0.0.1/r", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s"
        ))).isEqualTo(new OAuthConsentService.HandoffResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT, "Unknown or revoked client"));

        // Revoke clientA while handoffA is pending -> currentConsent returns empty and decideConsent returns INVALID_CLIENT
        repo.insertClient(new ClientRow(clientA, null, "Client A", List.of("http://127.0.0.1/a"), OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.NONE, T0, "owner", T0, "owner", null));
        assertThat(consentSvc.currentConsent(handoffA.rawHandoffToken())).isEmpty();
        assertThat(consentSvc.decideConsent(handoffA.rawHandoffToken(), consentSvc.pendingConsentId(handoffA.rawHandoffToken()).orElse("no-pending-consent"), true, null, "owner"))
            .isEqualTo(new OAuthConsentService.ConsentDecisionResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT, "Client is revoked"));

        // Saturated pending handoffs >= 256 -> TEMPORARILY_UNAVAILABLE
        OAuthConsentService saturatedConsent = new OAuthConsentService(runtime, new StubOAuthRepo() {
            @Override public Optional<ClientRow> findClient(OAuthClientId id) { return repo.findClient(id); }
            @Override public long countPendingHandoffs(Instant now) { return OAuthConsentService.MAX_PENDING_HANDOFFS; }
        }, _ -> {}, noopTxManager());
        assertThat(saturatedConsent.createHandoff(new OAuthConsentService.AuthorizeRequest(
            clientB.value(), "http://127.0.0.1/b", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "s"
        ))).isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
            r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.TEMPORARILY_UNAVAILABLE));

        // 5. OAuthKeyAdminService DB failure cleanup & VERIFY_ONLY force-retire + OAuthPruneService multi-batch (>=500) loops & null keyDir
        Map<String, LoadedSigningKey> disk = new ConcurrentHashMap<>();
        disk.put(kid.value(), activeKey);
        OAuthSigningKeyStore trackingStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.copyOf(disk); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId id) {
                try {
                    LoadedSigningKey k = toLoadedKey(id, KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
                    disk.put(id.value(), k);
                    return k;
                } catch (java.security.GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId id) { disk.remove(id.value()); }
        };
        OAuthKeyId verifyOnlyId = new OAuthKeyId("k_verify_only_1");
        LoadedSigningKey verifyKey = trackingStore.generateAndSaveKey(tempDir, verifyOnlyId);
        repo.keys.put(verifyOnlyId, new SigningKeyRow(verifyOnlyId, verifyKey.rawPublicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, T0, T0, null));
        repo.keys.put(kid, new SigningKeyRow(kid, activeKey.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, T0, null, null));

        OAuthKeyBootstrapService bs = new OAuthKeyBootstrapService(settings, trackingStore, repo, keyRingHolder, noopTxManager(), FIXED_CLOCK, new SecureRandom());
        OAuthKeyAdminService keyAdmin = new OAuthKeyAdminService(settings, trackingStore, repo, bs, _ -> {}, noopTxManager(), FIXED_CLOCK);
        // Force-retire VERIFY_ONLY key -> no replacement generated, key file deleted
        assertThat(keyAdmin.forceRetireKey(verifyOnlyId, "owner").state()).isEqualTo(OAuthKeyState.RETIRED);
        assertThat(disk).doesNotContainKey(verifyOnlyId.value());

        // Force-retire ACTIVE key when DB transaction fails -> generated replacement key file is cleaned up from disk
        OAuthRepository failingForceRepo = new StubOAuthRepo() {
            @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId id) {
                return Optional.of(new SigningKeyRow(kid, activeKey.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, T0, null, null));
            }
        };
        OAuthKeyAdminService failingKeyAdmin = new OAuthKeyAdminService(settings, trackingStore, failingForceRepo, bs, _ -> {}, noopTxManager(), FIXED_CLOCK);
        int diskBefore = disk.size();
        assertThatThrownBy(() -> failingKeyAdmin.forceRetireKey(kid, "owner")).isInstanceOf(IllegalStateException.class);
        assertThat(disk).hasSize(diskBefore);

        // Post-commit cleanup on forceRetireKey propagates fatal Error and unexpected RuntimeException
        OAuthKeyId errKeyId = new OAuthKeyId("k_verify_err_1");
        LoadedSigningKey errKey = trackingStore.generateAndSaveKey(tempDir, errKeyId);
        repo.keys.put(errKeyId, new SigningKeyRow(errKeyId, errKey.rawPublicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, T0, T0, null));
        OAuthKeyId rtKeyId = new OAuthKeyId("k_verify_rt_1");
        LoadedSigningKey rtKey = trackingStore.generateAndSaveKey(tempDir, rtKeyId);
        repo.keys.put(rtKeyId, new SigningKeyRow(rtKeyId, rtKey.rawPublicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, T0, T0, null));
        OAuthSigningKeyStore throwingDeleteStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path dir) { trackingStore.ensureSafeDirectory(dir); }
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path dir) { return trackingStore.loadAllKeys(dir); }
            @Override public LoadedSigningKey generateAndSaveKey(Path dir, OAuthKeyId id) { return trackingStore.generateAndSaveKey(dir, id); }
            @Override public void deleteKeyFileIfExists(Path dir, OAuthKeyId id) {
                if (id.equals(errKeyId)) {
                    throw new AssertionError("fatal key delete error");
                }
                if (id.equals(rtKeyId)) {
                    throw new IllegalStateException("unexpected runtime delete bug");
                }
                trackingStore.deleteKeyFileIfExists(dir, id);
            }
        };
        OAuthKeyAdminService strictCleanupAdmin = new OAuthKeyAdminService(settings, throwingDeleteStore, repo, bs, _ -> {}, noopTxManager(), FIXED_CLOCK);
        assertThatThrownBy(() -> strictCleanupAdmin.forceRetireKey(errKeyId, "owner"))
            .isInstanceOf(AssertionError.class)
            .hasMessageContaining("fatal key delete error");
        assertThatThrownBy(() -> strictCleanupAdmin.forceRetireKey(rtKeyId, "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unexpected runtime delete bug");

        // Multi-batch (>=500) loop across all 4 batch deleters + null keyDirectory retirement
        OAuthServerSettings nullDirSettings = new OAuthServerSettings(true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", null);
        AtomicInteger rtBatch = new AtomicInteger();
        AtomicInteger famBatch = new AtomicInteger();
        AtomicInteger codeBatch = new AtomicInteger();
        AtomicInteger dcrBatch = new AtomicInteger();
        List<String> fiveHundred = java.util.stream.IntStream.range(0, 500).mapToObj(i -> "item_" + i).toList();
        OAuthRepository multiBatchRepo = new StubOAuthRepo() {
            @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant before, int limit) { return List.of(kid); }
            @Override public int markSigningKeyRetired(OAuthKeyId id, Instant now) { return 1; }
            @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return rtBatch.getAndIncrement() == 0 ? fiveHundred : List.of("last"); }
            @Override public int deleteRefreshTokensByHashes(List<String> hashes) { return hashes.size(); }
            @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return famBatch.getAndIncrement() == 0 ? fiveHundred : List.of(); }
            @Override public int deleteTokenFamiliesByIds(List<String> ids) { return ids.size(); }
            @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return codeBatch.getAndIncrement() == 0 ? fiveHundred : List.of(); }
            @Override public int deleteAuthCodesByIds(List<String> ids) { return ids.size(); }
            @Override public List<String> findPrunableUnusedDcrClientIds(Instant before, int limit) { return dcrBatch.getAndIncrement() == 0 ? fiveHundred : List.of(); }
            @Override public int deleteClientById(String id) { return 1; }
        };
        OAuthPruneService multiPrune = new OAuthPruneService(multiBatchRepo, nullDirSettings, trackingStore, bs, noopTxManager(), FIXED_CLOCK);
        OAuthPruneService.PruneSummary multiSummary = multiPrune.pruneOnce(policy);
        assertThat(multiSummary.retiredKeys()).isEqualTo(1);
        assertThat(multiSummary.deletedRefreshTokens()).isEqualTo(501);
        assertThat(multiSummary.deletedTokenFamilies()).isEqualTo(500);
        assertThat(multiSummary.deletedAuthCodes()).isEqualTo(500);
        assertThat(multiSummary.deletedUnusedDcrClients()).isEqualTo(500);
    }

    private static LoadedSigningKey toLoadedKey(OAuthKeyId id, KeyPair kp) {
        byte[] x509 = kp.getPublic().getEncoded();
        byte[] raw = new byte[32];
        System.arraycopy(x509, x509.length - 32, raw, 0, 32);
        return new LoadedSigningKey(id, kp.getPrivate(), kp.getPublic(), Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
    }

    private static final class OAuthServicesFlowTestRepo extends StubOAuthRepo {
        final Map<OAuthKeyId, SigningKeyRow> keys = new ConcurrentHashMap<>();
        final Map<OAuthClientId, ClientRow> dcrClients = new ConcurrentHashMap<>();
        final Map<OAuthAuthCodeId, AuthCodeRow> codes = new ConcurrentHashMap<>();
        final Map<OAuthFamilyId, TokenFamilyRow> families = new ConcurrentHashMap<>();
        final Map<String, RefreshTokenRow> tokens = new ConcurrentHashMap<>();

        @Override public List<SigningKeyRow> listSigningKeys() { return List.copyOf(keys.values()); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.ofNullable(keys.get(keyId)); }
        @Override public void insertSigningKey(SigningKeyRow row) { keys.put(row.keyId(), row); }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
            SigningKeyRow r = keys.get(keyId);
            if (r == null || r.state() == OAuthKeyState.RETIRED) return 0;
            keys.put(keyId, new SigningKeyRow(r.keyId(), r.publicKeyBase64Url(), OAuthKeyState.RETIRED, r.createdAt(), retiredAt, retiredAt));
            return 1;
        }
        @Override public void insertClient(ClientRow row) { dcrClients.put(row.clientId(), row); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.ofNullable(dcrClients.get(clientId)); }
        @Override public long countActiveDcrClients() { return dcrClients.values().stream().filter(c -> !c.isRevoked()).count(); }
        @Override public void insertHandoff(AuthCodeRow row) { codes.put(row.id(), row); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String hash) { return codes.values().stream().filter(r -> hash.equals(r.handoffHash())).findFirst(); }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String hash) { return codes.values().stream().filter(r -> hash.equals(r.codeHash())).findFirst(); }
        @Override public int consumeHandoffDenied(String hash, Instant now, String by) {
            AuthCodeRow r = findAuthCodeByHandoffHash(hash).orElse(null);
            if (r == null || r.handedOffAt() != null) return 0;
            codes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, by, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
            return 1;
        }
        @Override public int consumeHandoffAndIssueCode(String hash, Instant now, String codeHash, String owner, String by, Instant exp) {
            AuthCodeRow r = findAuthCodeByHandoffHash(hash).orElse(null);
            if (r == null || r.handedOffAt() != null) return 0;
            codes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), codeHash, r.clientId(), owner, by, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, exp, null, null));
            return 1;
        }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId famId) {
            AuthCodeRow r = codes.get(id);
            if (r == null || r.consumedAt() != null) return 0;
            codes.put(id, new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(), r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), r.handedOffAt(), r.expiresAt(), now, famId.value()));
            return 1;
        }
        @Override public void insertTokenFamily(TokenFamilyRow row) { families.put(row.familyId(), row); }
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId id) { return Optional.ofNullable(families.get(id)); }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId id, Instant refAt, Instant expAt) {
            TokenFamilyRow f = families.get(id);
            if (f == null) return 0;
            families.put(id, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), refAt, expAt, f.revokedAt(), f.revokedBy(), f.revocationReason()));
            return 1;
        }
        @Override public int revokeTokenFamily(OAuthFamilyId id, Instant revAt, String by, OAuthRevocationReason reason) {
            TokenFamilyRow f = families.get(id);
            if (f == null || f.revokedAt() != null) return 0;
            families.put(id, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), f.refreshedAt(), f.expiresAt(), revAt, by, reason));
            return 1;
        }
        @Override public void insertRefreshToken(RefreshTokenRow row) { tokens.put(row.tokenHash(), row); }
        @Override public Optional<RefreshTokenRow> findRefreshToken(String hash) { return Optional.ofNullable(tokens.get(hash)); }
        @Override public int rotateRefreshTokenIfActive(String hash, Instant now) {
            RefreshTokenRow r = tokens.get(hash);
            if (r == null || r.rotatedAt() != null) return 0;
            TokenFamilyRow f = families.get(r.familyId());
            if (f == null || !f.isActiveAt(now)) return 0;
            tokens.put(hash, new RefreshTokenRow(r.tokenHash(), r.familyId(), r.issuedAt(), now));
            return 1;
        }
    }

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(@NonNull TransactionStatus status) {}
            @Override public void rollback(@NonNull TransactionStatus status) {}
        };
    }

    private record SimpleProvider<T>(T value) implements ObjectProvider<T> {
        @Override public @NonNull T getObject(Object @NonNull ... args) { return java.util.Objects.requireNonNull(value, "value"); }
        @Override public T getIfAvailable() { return value; }
        @Override public T getIfUnique() { return value; }
        @Override public @NonNull T getObject() { return java.util.Objects.requireNonNull(value, "value"); }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0415")
    @Test
    void adminConsentAndTokenServicesCoverRemainingValidationAndConcurrencyBoundaries(@TempDir Path tempDir) throws Exception {
        Path unusedKeysDir = tempDir.resolve("unused-keys");
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", unusedKeysDir
        );
        OAuthServerSettings disabledAdminSettings = new OAuthServerSettings(
            true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", unusedKeysDir
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime runtime = new OAuthServerRuntime(enabledSettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        OAuthServerRuntime disabledAdminRuntime = new OAuthServerRuntime(disabledAdminSettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        PlatformTransactionManager tx = noopTxManager();

        // 1. OAuthAdminService input validation + null/false policyPersistence
        StubOAuthRepo stubRepo = new StubOAuthRepo();
        OAuthAdminService adminNoPersist = new OAuthAdminService(runtime, stubRepo, null, _ -> {}, tx);
        assertThat(adminNoPersist.updateRuntimePolicy(OAuthRuntimePolicy.defaults(), "owner")).isFalse();

        OAuthAdminService adminFalsePersist = adminFalsePersist(runtime, stubRepo, tx);
        assertThat(adminFalsePersist.updateRuntimePolicy(OAuthRuntimePolicy.defaults(), "owner")).isFalse();

        assertThatThrownBy(() -> adminNoPersist.registerManualClient(null, List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("   ", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("x".repeat(201), List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("Ok", null, OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("Ok", List.of(), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("Ok", java.util.Collections.nCopies(11, "https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminNoPersist.registerManualClient("Ok", java.util.Collections.singletonList(null), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);

        // 2. OAuthConsentService: long client name truncation (>62 suffix), empty scope/state/ownerId, disabled admin mode, and concurrent race (0 updated)
        OAuthClientId longCid = new OAuthClientId("oc_" + "-".repeat(45));
        stubRepo.insertClient(new ClientRow(
            longCid, null, "LongIdClient", List.of("https://a.example/cb"),
            OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.NONE, T0, "owner", null, null, null
        ));

        OAuthConsentService disabledConsent = new OAuthConsentService(disabledAdminRuntime, stubRepo, _ -> {}, tx);
        assertThat(disabledConsent.currentConsent("any-cookie")).isEmpty();
        assertThat(disabledConsent.decideConsent("any-cookie", disabledConsent.pendingConsentId("any-cookie").orElse("no-pending-consent"), true, null, "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));

        Map<String, AuthCodeRow> byHandoff = new ConcurrentHashMap<>();
        AtomicInteger denyUpdates = new AtomicInteger(0);
        AtomicInteger approveUpdates = new AtomicInteger(0);
        StubOAuthRepo raceRepo = new StubOAuthRepo() {
            @Override public Optional<ClientRow> findClient(OAuthClientId id) { return stubRepo.findClient(id); }
            @Override public void insertHandoff(AuthCodeRow row) { byHandoff.put(row.handoffHash(), row); }
            @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String h) { return Optional.ofNullable(byHandoff.get(h)); }
            @Override public int consumeHandoffDenied(String h, Instant t, String by) { return denyUpdates.get(); }
            @Override public int consumeHandoffAndIssueCode(String h, Instant t, String ch, String o, String by, Instant exp) { return approveUpdates.get(); }
        };
        OAuthConsentService raceConsent = new OAuthConsentService(runtime, raceRepo, _ -> {}, tx);
        assertThat(raceConsent.currentConsent(null)).isEmpty();
        assertThat(raceConsent.currentConsent("   ")).isEmpty();
        assertThat(raceConsent.decideConsent(null, raceConsent.pendingConsentId(null).orElse("no-pending-consent"), true, null, "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(raceConsent.decideConsent("   ", raceConsent.pendingConsentId("   ").orElse("no-pending-consent"), true, null, "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));

        String verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
        );
        var startedEmptyState = (OAuthConsentService.HandoffResult.Created) raceConsent.createHandoff(new OAuthConsentService.AuthorizeRequest(
            longCid.value(), "https://a.example/cb", "code",
            challenge, "S256", "https://mcp.example/mcp", "", ""
        ));
        var pendingLong = raceConsent.currentConsent(startedEmptyState.rawHandoffToken()).orElseThrow();
        assertThat(pendingLong.suggestedOwnerId()).isEqualTo("oauth:c" + "-".repeat(45));

        // Concurrent consume race returning 0 on both deny and approve -> Rejected(INVALID_GRANT)
        assertThat(raceConsent.decideConsent(startedEmptyState.rawHandoffToken(), raceConsent.pendingConsentId(startedEmptyState.rawHandoffToken()).orElse("no-pending-consent"), false, null, "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));
        assertThat(raceConsent.decideConsent(startedEmptyState.rawHandoffToken(), raceConsent.pendingConsentId(startedEmptyState.rawHandoffToken()).orElse("no-pending-consent"), true, "   ", "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_GRANT));

        // Now allow approval with blank requestedOwnerId and empty state "" -> omits &state= param cleanly
        approveUpdates.set(1);
        var approvedEmptyState = (OAuthConsentService.ConsentDecisionResult.Redirect) raceConsent.decideConsent(
            startedEmptyState.rawHandoffToken(), raceConsent.pendingConsentId(startedEmptyState.rawHandoffToken()).orElse("no-pending-consent"), true, "   ", "owner"
        );
        assertThat(approvedEmptyState.redirectUrl()).doesNotContain("state=");

        // 3. OAuthTokenService: revoke null clientId, cross-client JWT access token isolation, and concurrent 0-row JWT revoke
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(tools.jackson.databind.json.JsonMapper.shared());
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("ok_jwt_rev_1");
        LoadedSigningKey activeKey = toLoadedKey(kid, kp);
        keyRingHolder.publish(new OAuthKeyRingSnapshot(activeKey, Map.of(kid.value(), activeKey)));

        var clientA = adminNoPersist.registerManualClient("ClientA", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner").client();
        var clientB = adminNoPersist.registerManualClient("ClientB", List.of("https://b.example/cb"), OAuthClientAuthMethod.NONE, "owner").client();

        OAuthServicesFlowTestRepo flowRepo = new OAuthServicesFlowTestRepo();
        flowRepo.insertClient(clientA);
        flowRepo.insertClient(clientB);
        OAuthConsentService flowConsent = new OAuthConsentService(runtime, flowRepo, _ -> {}, tx);
        OAuthTokenService flowTokenSvc = new OAuthTokenService(runtime, flowRepo, codec, _ -> {}, tx);

        var handoffA = (OAuthConsentService.HandoffResult.Created) flowConsent.createHandoff(new OAuthConsentService.AuthorizeRequest(
            clientA.clientId().value(), "https://a.example/cb", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", null
        ));
        String codeA = ((OAuthConsentService.ConsentDecisionResult.Redirect) flowConsent.decideConsent(handoffA.rawHandoffToken(), flowConsent.pendingConsentId(handoffA.rawHandoffToken()).orElse("no-pending-consent"), true, "oauth:alice", "owner"))
            .redirectUrl().split("code=")[1];
        var issuedA = (OAuthTokenService.TokenExchangeResult.Issued) flowTokenSvc.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", codeA, "https://a.example/cb", verifier, null, "https://mcp.example/mcp", clientA.clientId().value(), null, OAuthClientAuthMethod.NONE
        ));

        assertThat(flowTokenSvc.revokeToken("tok", null, null, OAuthClientAuthMethod.NONE)).isFalse();
        // ClientB attempting to revoke ClientA's JWT access token -> RFC 7009 cross-client isolation returns true without revoking ClientA's family
        assertThat(flowTokenSvc.revokeToken(issuedA.accessToken(), clientB.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(flowRepo.families.values()).allMatch(f -> f.revokedAt() == null);
        // ClientA revoking its own JWT twice -> first revokes (1), second sees already-revoked family (0) and still returns true
        assertThat(flowTokenSvc.revokeToken(issuedA.accessToken(), clientA.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(flowRepo.families.values()).allMatch(f -> f.revokedAt() != null && f.revocationReason() == OAuthRevocationReason.TOKEN_REVOKED);
        assertThat(flowTokenSvc.revokeToken(issuedA.accessToken(), clientA.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(flowRepo.families.values()).allMatch(f -> f.revokedAt() != null && f.revocationReason() == OAuthRevocationReason.TOKEN_REVOKED);

        // 4. OAuthUriPolicy static URL validation & OAuthRepository default methods coverage
        OAuthUriPolicy.validateConfiguredUrls(null, null, null, false, false);
        OAuthUriPolicy.validateConfiguredUrls(
            "https://mcp.example/mcp/", "https://admin.example/oauth/authorize/", "https://MCP.EXAMPLE:443/mcp", true, true
        );
        OAuthUriPolicy.validateConfiguredUrls(
            "https://mcp.example/mcp", "https://admin.example/proxy/oauth/authorize", "", true, false
        );
        OAuthUriPolicy.validateConfiguredUrls("", "", "https://mcp.example/mcp", false, true);
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("", "https://admin.example/oauth/authorize", "", true, false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_OAUTH_PUBLIC_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("https://mcp.example/mcp", "", "", true, false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_OAUTH_AUTHORIZATION_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("", "", "", false, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("https://mcp.example/mcp", "https://admin.example/other", "https://mcp.example/mcp"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("/oauth/authorize");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("https://a.example/mcp", "https://admin.example/oauth/authorize", "https://b.example/mcp"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("same MCP resource URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("https://admin.example/oauth/authorize", "https://admin.example/oauth/authorize", ""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_OAUTH_PUBLIC_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("https://mcp.example/mcp", "https://mcp.example/oauth/authorize", "https://mcp.example/mcp"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_OAUTH_PUBLIC_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("", "https://admin.example/oauth/authorize", "https://admin.example/oauth/authorize"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("", "https://admin.example/oauth/authorize", "https://admin.example/mcp"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");

        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthRuntimePolicy dcrAllowPolicy = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("app.example", "[::1]"));
        assertThat(uriPolicy.isAllowedDcrRedirect(null, dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://app.example/cb", null)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https:///no-host", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://127.0.0.1/cb", dcrAllowPolicy)).isTrue();
        assertThat(uriPolicy.isAllowedDcrRedirect("ftp://127.0.0.1/cb", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("http://app.example/cb", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://app.example/cb", dcrAllowPolicy)).isTrue();

        // 5. OAuthOperatingMode & OAuthServerSettings boundaries
        assertThat(OAuthOperatingMode.of(true, false, false)).isEqualTo(OAuthOperatingMode.MIXED);
        assertThat(OAuthOperatingMode.of(false, true, true)).isEqualTo(OAuthOperatingMode.MIXED);
        OAuthServerSettings.Snapshot nullUrlSnap = new OAuthServerSettings.Snapshot(false, false, true, null, null, null);
        assertThat(nullUrlSnap.publicUrl()).isEmpty();
        assertThat(nullUrlSnap.authorizationUrl()).isEmpty();
        assertThat(nullUrlSnap.adminMcpResourceUrl()).isEmpty();
        assertThatThrownBy(() -> nullUrlSnap.withMode(OAuthOperatingMode.MIXED))
            .isInstanceOf(IllegalArgumentException.class);
        OAuthServerSettings pausedWhileOff = new OAuthServerSettings(nullUrlSnap, null, false);
        assertThat(pausedWhileOff.paused()).isFalse();
        assertThat(pausedWhileOff.toString()).contains("forceOff=false");
        OAuthServerSettings forcedOffSettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(true, true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp"),
            null, true
        );
        assertThat(forcedOffSettings.mode()).isEqualTo(OAuthOperatingMode.OFF);
        forcedOffSettings.publish(forcedOffSettings.snapshot());
        assertThatThrownBy(() -> forcedOffSettings.publish(forcedOffSettings.snapshot().withMode(OAuthOperatingMode.ON)))
            .isInstanceOf(IllegalStateException.class);

        // 6. OAuthRuntimePolicy boundaries (TTL upper bound, DCR max clients, host allowlist edge cases)
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS + 1),
            Duration.ofSeconds(OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(120), Duration.ofSeconds(300), false, 100, Duration.ofSeconds(3600)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(900), Duration.ofSeconds(3600), Duration.ofSeconds(120),
            Duration.ofSeconds(300), false, 0, Duration.ofSeconds(3600)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(900), Duration.ofSeconds(3600), Duration.ofSeconds(120),
            Duration.ofSeconds(300), false, OAuthRuntimePolicy.MAX_DCR_MAX_CLIENTS + 1, Duration.ofSeconds(3600)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThat(dcrAllowPolicy.allowsDcrRedirectHost(null)).isFalse();
        assertThat(dcrAllowPolicy.allowsDcrRedirectHost("   ")).isFalse();
        assertThat(dcrAllowPolicy.allowsDcrRedirectHost("[::1]")).isTrue();
        assertThat(OAuthRuntimePolicy.parseHostList(null)).isEmpty();
        assertThat(OAuthRuntimePolicy.parseHostList("   ")).isEmpty();
        assertThat(OAuthRuntimePolicy.parseHostList(", , ")).isEmpty();
        assertThat(OAuthRuntimePolicy.defaults().withDcrRedirectHosts(null).dcrRedirectHosts()).isEmpty();
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(java.util.Collections.singletonList(null)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("a".repeat(254))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("[not-ipv6]")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("[::1")))
            .isInstanceOf(IllegalArgumentException.class);
        List<String> tooManyHosts = java.util.stream.IntStream.rangeClosed(1, OAuthRuntimePolicy.MAX_DCR_REDIRECT_HOSTS + 1)
            .mapToObj(i -> "host" + i + ".example")
            .toList();
        assertThatThrownBy(() -> OAuthRuntimePolicy.defaults().withDcrRedirectHosts(tooManyHosts))
            .isInstanceOf(IllegalArgumentException.class);

        // 7. OAuthPruner non-zero summary counter paths
        ReapGate alwaysAllowed = new ReapGate(null, null) {
            @Override public ReapPermission permission() { return new ReapPermission.Allowed(); }
        };
        OAuthSigningKeyStore noopKeys = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.of(); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) { throw new UnsupportedOperationException(); }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {}
        };
        for (int kind = 0; kind < 4; kind++) {
            AtomicInteger mutationHits = new AtomicInteger();
            OAuthRepository counterRepo = counterRepo(kind, mutationHits);
            OAuthKeyBootstrapService bs = new OAuthKeyBootstrapService(enabledSettings, noopKeys, counterRepo, keyRingHolder, tx, FIXED_CLOCK, new SecureRandom());
            OAuthPruneService ps = new OAuthPruneService(counterRepo, enabledSettings, noopKeys, bs, tx, FIXED_CLOCK);
            new OAuthPruner(enabledSettings, policyHolder, ps, alwaysAllowed).runScheduled();
            assertThat(mutationHits.get()).as("OAuthPruner kind=%d must perform its prune mutation", kind).isEqualTo(1);
        }

        assertThat(stubRepo.markClientAuthorizedIfFirst(longCid, T0)).isZero();
        assertThat(stubRepo.invalidateAllUnconsumedAuthCodes(T0)).isZero();
        assertThat(stubRepo.denyPendingHandoffsByClient(longCid, T0, "owner")).isZero();
        assertThat(stubRepo.invalidateUnconsumedAuthCodesByClient(longCid, T0)).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0416")
    @Test
    void oauthKeyBootstrapServiceHandlesNullKeyDirInsertCleanupFailuresAndKeyMismatchValidation(@TempDir Path tempDir) throws Exception {
        PlatformTransactionManager tx = noopTxManager();
        KeyPair kp1 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair kp2 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId activeId = new OAuthKeyId("ok_boot_active");
        OAuthKeyId retiredId = new OAuthKeyId("ok_boot_retired");
        OAuthKeyId missingVerifyId = new OAuthKeyId("ok_boot_verify_missing");
        LoadedSigningKey loadedActive = toLoadedKey(activeId, kp1);
        LoadedSigningKey loadedMismatched = toLoadedKey(activeId, kp2);

        // 1. reloadAndPublishKeyRing returns cleanly without touching repo/store when keyDirectory is null
        OAuthServerSettings.KeyRingHolder holder = new OAuthServerSettings.KeyRingHolder();
        OAuthKeyBootstrapService nullDirBootstrap = nullDirBootstrap(loadedActive, activeId, holder, tx);
        nullDirBootstrap.reloadAndPublishKeyRing();
        assertThat(holder.current().activeKey()).contains(loadedActive);

        // ensureKeyRing short-circuits when an active key is already present
        nullDirBootstrap.ensureKeyRing();
        assertThat(holder.current().activeKey()).contains(loadedActive);

        // 2. reloadAndPublishKeyRing tolerates null DB list by publishing empty snapshot
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", tempDir.resolve("oauth-boot-keys")
        );
        OAuthServerSettings.KeyRingHolder nullListHolder = new OAuthServerSettings.KeyRingHolder();
        OAuthRepository nullListRepo = new StubOAuthRepo() {
            @Override public List<SigningKeyRow> listSigningKeys() { return null; }
        };
        OAuthSigningKeyStore emptyDiskStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.of(); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) { return toLoadedKeyQuietly(keyId); }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {}
        };
        new OAuthKeyBootstrapService(enabledSettings, emptyDiskStore, nullListRepo, nullListHolder, tx, FIXED_CLOCK, new SecureRandom())
            .reloadAndPublishKeyRing();
        assertThat(nullListHolder.current().activeKey()).isEmpty();

        // 3. Active DB key missing from disk fails closed with IllegalStateException
        OAuthRepository missingDiskActiveRepo = new StubOAuthRepo() {
            @Override public List<SigningKeyRow> listSigningKeys() {
                return List.of(new SigningKeyRow(activeId, loadedActive.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, T0, null, null));
            }
        };
        OAuthKeyBootstrapService missingDiskBootstrap = new OAuthKeyBootstrapService(
            enabledSettings, emptyDiskStore, missingDiskActiveRepo, new OAuthServerSettings.KeyRingHolder(), tx, FIXED_CLOCK, new SecureRandom()
        );
        assertThatThrownBy(missingDiskBootstrap::ensureKeyRing)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("missing from key directory");

        // 4. DB/disk public key mismatch fails closed; RETIRED and missing VERIFY_ONLY rows are skipped
        OAuthRepository mismatchRepo = new StubOAuthRepo() {
            @Override public List<SigningKeyRow> listSigningKeys() {
                return List.of(
                    new SigningKeyRow(retiredId, loadedActive.rawPublicKeyBase64Url(), OAuthKeyState.RETIRED, T0, T0, T0),
                    new SigningKeyRow(missingVerifyId, loadedActive.rawPublicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, T0, T0, null),
                    new SigningKeyRow(activeId, loadedActive.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, T0, null, null)
                );
            }
        };
        OAuthSigningKeyStore mismatchDiskStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.of(activeId.value(), loadedMismatched); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) { throw new AssertionError(); }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {}
        };
        assertThatThrownBy(() -> new OAuthKeyBootstrapService(
            enabledSettings, mismatchDiskStore, mismatchRepo, new OAuthServerSettings.KeyRingHolder(), tx, FIXED_CLOCK, new SecureRandom()
        ).ensureKeyRing())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Public key mismatch");

        // 5. DB insert failure cleans up newly generated key file AND preserves primary DB exception if cleanup throws UncheckedIOException or UnsafeStorageException
        OAuthRepository failingInsertRepo = new StubOAuthRepo() {
            @Override public void insertSigningKey(SigningKeyRow row) {
                throw new IllegalStateException("simulated db insert failure");
            }
        };
        for (RuntimeException cleanupError : java.util.Arrays.asList(
            null,
            new UncheckedIOException(new IOException("cleanup io failure")),
            new UnsafeStorageException(tempDir.resolve("oauth-boot-keys").toString(), "cleanup unsafe storage")
        )) {
            AtomicInteger deleteCalls = new AtomicInteger();
            OAuthSigningKeyStore cleanupStore = new OAuthSigningKeyStore() {
                @Override public void ensureSafeDirectory(Path directory) {}
                @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.of(); }
                @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) {
                    return toLoadedKeyQuietly(keyId);
                }
                @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {
                    deleteCalls.incrementAndGet();
                    if (cleanupError != null) {
                        throw cleanupError;
                    }
                }
            };
            OAuthKeyBootstrapService failingBootstrap = new OAuthKeyBootstrapService(
                enabledSettings, cleanupStore, failingInsertRepo, new OAuthServerSettings.KeyRingHolder(), tx, FIXED_CLOCK, new SecureRandom()
            );
            assertThatThrownBy(failingBootstrap::ensureKeyRing)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated db insert failure");
            assertThat(deleteCalls.get()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0417")
    @Test
    void uriPolicyAndServerSettingsRejectStrictBoundaryViolations() {
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthRuntimePolicy dcrAllowPolicy = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("app.example"));

        for (String badUri : List.of(
            "https://a.example:0/cb",
            "https://a.example:99999/cb",
            " https://a.example/cb",
            "https://a.example/cb ",
            "https://a.example/a;b/cb",
            "https://a.example/cb;jsessionid=1",
            "https://a.example./cb"
        )) {
            assertThatThrownBy(() -> uriPolicy.validateRedirectUriForRegistration(badUri, OAuthRegistrationKind.MANUAL))
                .as("validateRedirectUriForRegistration(%s)", badUri)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(uriPolicy.isAllowedDcrRedirect("https://app.example/a;b", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://app.example./cb", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://app.example/cb#frag", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://u@app.example/cb", dcrAllowPolicy)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect(" https://app.example/cb", dcrAllowPolicy)).isFalse();
        assertThatThrownBy(() -> uriPolicy.normalizeResourceUrl("https://mcp.example./mcp"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uriPolicy.normalizeResourceUrl(" https://mcp.example/mcp"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uriPolicy.normalizeResourceUrl("https://mcp.example:0/mcp"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthUriPolicy.validateNonEmptyUrlCrossInvariants("   ", "", ""))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthUriPolicy.validateConfiguredUrls("   ", "https://admin.example/oauth/authorize", "", true, false))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uriPolicy.originOf("https://a.example:99999/cb"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uriPolicy.hostOf("https://a.example./cb"))
            .isInstanceOf(IllegalArgumentException.class);

        for (String badAddr : List.of(" https://mcp.example/mcp", "https://mcp.example/mcp ", "https://mcp.example/m\0cp", "https://mcp.example/m\ncp", "https://mcp.example/m\u200Bcp")) {
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(true, true, false, badAddr, "https://admin.example/oauth/authorize", "https://mcp.example/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(true, true, false, "https://mcp.example/mcp", badAddr, "https://mcp.example/mcp"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OAuthServerSettings.Snapshot(true, true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", badAddr))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0418")
    @Test
    void adminServiceValidatesInputsAndIsolatesAuditFailures(@TempDir Path tempDir) {
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", tempDir.resolve("unused-keys")
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerRuntime runtime = new OAuthServerRuntime(
            enabledSettings, policyHolder, new OAuthServerSettings.KeyRingHolder(), new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom()
        );
        OAuthServicesFlowTestRepo flowRepo = new OAuthServicesFlowTestRepo();
        AtomicInteger auditAttempts = new AtomicInteger();
        AuditLog failingAudit = _ -> {
            auditAttempts.incrementAndGet();
            throw new AuditFailedException("simulated audit failure");
        };
        OAuthAdminService admin = new OAuthAdminService(runtime, flowRepo, new SimpleProvider<>(_ -> true), failingAudit, noopTxManager());

        assertThatThrownBy(() -> admin.registerManualClient("\u00A0", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.registerManualClient("Ok", List.of(" https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.registerManualClient("Ok", List.of("https://a.example/c\nb"), OAuthClientAuthMethod.NONE, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.registerManualClient("Ok", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner\n"))
            .isInstanceOf(IllegalArgumentException.class);

        ClientRow registered = admin.registerManualClient("AuditSafe", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner").client();
        assertThat(auditAttempts.get()).isEqualTo(1);
        assertThatThrownBy(() -> admin.updateManualClient(registered.clientId(), "AuditSafe2", List.of("https://a.example/cb"), "owner\0"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.revokeClient(registered.clientId(), "owner\t"))
            .isInstanceOf(IllegalArgumentException.class);
        OAuthRuntimePolicy nextPolicy = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("app.example"));
        assertThatThrownBy(() -> admin.updateRuntimePolicy(nextPolicy, "owner\r"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(admin.updateRuntimePolicy(nextPolicy, "owner")).isTrue();
        assertThat(policyHolder.current()).isEqualTo(nextPolicy);
        assertThat(auditAttempts.get()).isEqualTo(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0419")
    @Test
    void consentAndTokenServicesRejectHiddenCharsOuterWhitespaceAndRevokeExpiredJwt(@TempDir Path tempDir) throws Exception {
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime runtime = dcrEnabledRuntime(keyRingHolder, tempDir.resolve("unused-keys"));
        OAuthServicesFlowTestRepo flowRepo = new OAuthServicesFlowTestRepo();
        PlatformTransactionManager tx = noopTxManager();
        AuditLog failingAudit = _ -> {
            throw new AuditFailedException("simulated audit failure");
        };
        OAuthAdminService admin = new OAuthAdminService(runtime, flowRepo, null, failingAudit, tx);
        OAuthConsentService consent = new OAuthConsentService(runtime, flowRepo, failingAudit, tx);
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(tools.jackson.databind.json.JsonMapper.shared());
        OAuthTokenService tokens = new OAuthTokenService(runtime, flowRepo, codec, failingAudit, tx);

        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("ok_boundary_01");
        LoadedSigningKey activeKey = toLoadedKey(kid, kp);
        OAuthKeyRingSnapshot ring = new OAuthKeyRingSnapshot(activeKey, Map.of(kid.value(), activeKey));
        keyRingHolder.publish(ring);
        ClientRow registered = admin.registerManualClient("TokenBoundary", List.of("https://a.example/cb"), OAuthClientAuthMethod.NONE, "owner").client();

        String verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
        );
        assertThat(consent.createHandoff(new OAuthConsentService.AuthorizeRequest(
            registered.clientId().value(), "https://a.example/cb", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "ok\u200Bstate"
        ))).isInstanceOfSatisfying(OAuthConsentService.HandoffResult.Rejected.class,
            r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        var handoff = (OAuthConsentService.HandoffResult.Created) consent.createHandoff(new OAuthConsentService.AuthorizeRequest(
            registered.clientId().value(), "https://a.example/cb", "code", challenge, "S256", "https://mcp.example/mcp", "mcp:tools", "clean"
        ));
        String cid = consent.pendingConsentId(handoff.rawHandoffToken()).orElseThrow();
        for (String badCid : List.of(" " + cid, cid + " ", cid + "\n")) {
            assertThat(consent.decideConsent(handoff.rawHandoffToken(), badCid, true, "oauth:alice", "owner"))
                .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                    r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        }
        assertThat(consent.decideConsent(handoff.rawHandoffToken(), cid, true, "oauth:alice", "owner\n"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(consent.decideConsent(handoff.rawHandoffToken(), cid, true, " oauth:alice", "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        assertThat(consent.decideConsent(handoff.rawHandoffToken(), cid, true, "oauth:alice\0", "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));

        var dcrNbsp = (OAuthTokenService.DcrResult.Registered) tokens.registerDcrClient("\u00A0", List.of("http://127.0.0.1/cb"), null);
        assertThat(dcrNbsp.clientName()).isEqualTo(OAuthProtocolConstants.DEFAULT_DCR_CLIENT_NAME);
        assertThat(tokens.registerDcrClient("Bad", List.of("http://127.0.0.1/cb"), " none"))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_CLIENT_METADATA));
        assertThat(tokens.registerDcrClient("Bad", List.of(" http://127.0.0.1/cb"), null))
            .isEqualTo(new OAuthTokenService.DcrResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REDIRECT_URI));

        for (OAuthTokenService.TokenRequest badReq : List.of(
            new OAuthTokenService.TokenRequest("authorization_code", " code", "https://a.example/cb", verifier, null, "https://mcp.example/mcp", registered.clientId().value(), null, OAuthClientAuthMethod.NONE),
            new OAuthTokenService.TokenRequest("authorization_code", "c\n", "https://a.example/cb", verifier, null, "https://mcp.example/mcp", registered.clientId().value(), null, OAuthClientAuthMethod.NONE),
            new OAuthTokenService.TokenRequest("authorization_code", "code", " https://a.example/cb", verifier, null, "https://mcp.example/mcp", registered.clientId().value(), null, OAuthClientAuthMethod.NONE),
            new OAuthTokenService.TokenRequest("authorization_code", "code", "https://a.example/cb", " " + verifier, null, "https://mcp.example/mcp", registered.clientId().value(), null, OAuthClientAuthMethod.NONE),
            new OAuthTokenService.TokenRequest("refresh_token", null, null, null, " ort_123", "https://mcp.example/mcp", registered.clientId().value(), null, OAuthClientAuthMethod.NONE),
            new OAuthTokenService.TokenRequest("refresh_token", null, null, null, "ort_123", "https://mcp.example/mcp", " " + registered.clientId().value(), null, OAuthClientAuthMethod.NONE)
        )) {
            assertThat(tokens.exchangeToken(badReq))
                .isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError.INVALID_REQUEST));
        }
        AtomicInteger repoTokenLookupCalls = new AtomicInteger();
        OAuthTokenService countingTokens = new OAuthTokenService(runtime, new StubOAuthRepo() {
            @Override public Optional<ClientRow> findClient(OAuthClientId clientId) {
                return clientId.equals(registered.clientId()) ? Optional.of(registered) : Optional.empty();
            }
            @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) {
                repoTokenLookupCalls.incrementAndGet();
                return Optional.empty();
            }
        }, codec, failingAudit, tx);
        assertThat(countingTokens.revokeToken("tok\n", registered.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(countingTokens.revokeToken(" tok", registered.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(repoTokenLookupCalls.get()).isZero();

        OAuthFamilyId expiredFam = OAuthFamilyId.random();
        flowRepo.insertTokenFamily(new TokenFamilyRow(
            expiredFam, registered.clientId(), "oauth:alice", "https://mcp.example/mcp", "mcp:tools", "owner",
            T0.minusSeconds(600), null, T0.plusSeconds(3600), null, null, null
        ));
        String expiredJwt = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            activeKey, "https://mcp.example", "https://mcp.example/mcp",
            new OAuthAccessTokenCodec.AccessTokenSubject(
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("oauth:alice"),
                registered.clientId(), expiredFam, java.util.Set.of(io.github.jaeseongs95.opermand.domain.oauth.OAuthScope.MCP_TOOLS)
            ),
            T0.minusSeconds(600), T0.minusSeconds(60)
        ));
        assertThat(codec.verify(expiredJwt, ring, "https://mcp.example", "https://mcp.example/mcp", T0, true))
            .isInstanceOf(OAuthAccessTokenCodec.VerifyResult.ExpiredValidSignature.class);
        assertThat(tokens.revokeToken(expiredJwt, registered.clientId().value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(flowRepo.findTokenFamily(expiredFam).orElseThrow().revokedAt()).isEqualTo(T0);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0420")
    @Test
    void accessTokenCodecRejectsPaddingAndNonCanonicalBase64Url() throws Exception {
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(tools.jackson.databind.json.JsonMapper.shared());
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        OAuthKeyId kid = new OAuthKeyId("ok_canonical_1");
        LoadedSigningKey activeKey = toLoadedKey(kid, kp);
        OAuthKeyRingSnapshot ring = new OAuthKeyRingSnapshot(activeKey, Map.of(kid.value(), activeKey));
        OAuthClientId clientId = new OAuthClientId("oc_canonical_client_1");
        OAuthFamilyId familyId = OAuthFamilyId.random();

        String validJwt = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            activeKey, "https://mcp.example", "https://mcp.example/mcp",
            new OAuthAccessTokenCodec.AccessTokenSubject(
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("oauth:alice"),
                clientId, familyId, java.util.Set.of(io.github.jaeseongs95.opermand.domain.oauth.OAuthScope.MCP_TOOLS)
            ),
            T0, T0.plusSeconds(300)
        ));
        assertThat(codec.verify(validJwt + "==", ring, "https://mcp.example", "https://mcp.example/mcp", T0, true))
            .isInstanceOfSatisfying(OAuthAccessTokenCodec.VerifyResult.Invalid.class,
                inv -> assertThat(inv.reason()).isNotBlank());
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        int lastIdx = alphabet.indexOf(validJwt.charAt(validJwt.length() - 1));
        String nonCanonicalJwt = validJwt.substring(0, validJwt.length() - 1) + alphabet.charAt(lastIdx ^ 1);
        assertThat(codec.verify(nonCanonicalJwt, ring, "https://mcp.example", "https://mcp.example/mcp", T0, true))
            .isInstanceOfSatisfying(OAuthAccessTokenCodec.VerifyResult.Invalid.class,
                inv -> assertThat(inv.reason()).isNotBlank());

        // Signed JWT whose jti contains hidden Unicode or outer whitespace must be rejected in both verify paths
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        for (String badJti : List.of("jti\u200Bhidden", "jti\u202Ebidi", " jti-leading", "jti-trailing ")) {
            Map<String, Object> header = Map.of("alg", "EdDSA", "typ", "at+jwt", "kid", kid.value());
            Map<String, Object> payload = Map.of(
                "iss", "https://mcp.example",
                "aud", "https://mcp.example/mcp",
                "sub", "oauth:alice",
                "jti", badJti,
                "fam", familyId.value(),
                "client_id", clientId.value(),
                "scope", "mcp:tools",
                "iat", T0.getEpochSecond(),
                "nbf", T0.getEpochSecond(),
                "exp", T0.plusSeconds(300).getEpochSecond()
            );
            String signingInput = b64.encodeToString(tools.jackson.databind.json.JsonMapper.shared().writeValueAsBytes(header))
                + "."
                + b64.encodeToString(tools.jackson.databind.json.JsonMapper.shared().writeValueAsBytes(payload));
            java.security.Signature sig = java.security.Signature.getInstance("Ed25519");
            sig.initSign(activeKey.privateKey());
            sig.update(signingInput.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String forged = signingInput + "." + b64.encodeToString(sig.sign());
            assertThat(codec.verify(forged, ring, "https://mcp.example", "https://mcp.example/mcp", T0, true))
                .isEqualTo(new OAuthAccessTokenCodec.VerifyResult.Invalid("invalid_claim_shape"));
            assertThat(codec.verifyClaimsIgnoringExpiry(forged, ring, "https://mcp.example", "https://mcp.example/mcp", T0))
                .isEmpty();
        }
    }

    private static OAuthServerRuntime dcrEnabledRuntime(OAuthServerSettings.KeyRingHolder keyRingHolder, Path keyDir) {
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", keyDir
        );
        OAuthRuntimePolicy dcrEnabledPolicy = new OAuthRuntimePolicy(
            Duration.ofSeconds(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS),
            Duration.ofSeconds(OAuthRuntimePolicy.DEFAULT_HANDOFF_TTL_SECONDS),
            true,
            OAuthRuntimePolicy.DEFAULT_DCR_MAX_CLIENTS,
            Duration.ofSeconds(OAuthRuntimePolicy.DEFAULT_PRUNE_RETENTION_SECONDS)
        );
        return new OAuthServerRuntime(
            enabledSettings, new OAuthServerSettings.RuntimePolicyHolder(dcrEnabledPolicy),
            keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom()
        );
    }

    private static LoadedSigningKey toLoadedKeyQuietly(OAuthKeyId id) {
        try {
            return toLoadedKey(id, KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static OAuthPruneService pruneService(OAuthServerSettings enabledSettings, OAuthServerSettings.KeyRingHolder keyRingHolder, AtomicInteger pruneCalls) {
        OAuthRepository stubRepo = new StubOAuthRepo() {
            @Override
            public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant threshold, int limit) {
                pruneCalls.incrementAndGet();
                return List.of();
            }

            @Override
            public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) {
                return pruneCalls.get() == 1 ? List.of() : List.of("h1");
            }

            @Override
            public int deleteRefreshTokensByHashes(List<String> hashes) {
                return hashes.size();
            }
        };
        OAuthSigningKeyStore noopKeyStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { return Map.of(); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) { throw new UnsupportedOperationException(); }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {}
        };
        OAuthKeyBootstrapService bootstrapService = new OAuthKeyBootstrapService(
            enabledSettings, noopKeyStore, stubRepo, keyRingHolder, noopTxManager(), FIXED_CLOCK, new SecureRandom()
        );
        return new OAuthPruneService(stubRepo, enabledSettings, noopKeyStore, bootstrapService, noopTxManager(), FIXED_CLOCK);
    }

    private static OAuthRepository batchPruneRepo(OAuthKeyId verifyKid, OAuthServicesFlowTestRepo fullRepo) {
        AtomicInteger dcrRounds = new AtomicInteger();
        return new StubOAuthRepo() {
            @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant threshold, int limit) { return List.of(verifyKid); }
            @Override public int markSigningKeyRetired(OAuthKeyId id, Instant retiredAt) { return 1; }
            @Override public List<SigningKeyRow> listSigningKeys() { return List.copyOf(fullRepo.keys.values()); }
            @Override public List<String> findPrunableUnusedDcrClientIds(Instant before, int limit) {
                return dcrRounds.getAndIncrement() == 0 ? List.of("oc_fk_conflict", "oc_clean_del") : List.of();
            }
            @Override public int deleteClientById(String id) {
                if ("oc_fk_conflict".equals(id)) {
                    throw new org.springframework.dao.DataIntegrityViolationException("concurrent FK reference");
                }
                return 1;
            }
        };
    }

    private static OAuthAdminService adminFalsePersist(OAuthServerRuntime runtime, StubOAuthRepo stubRepo, PlatformTransactionManager tx) {
        ObjectProvider<OAuthPolicyPersistencePort> falsePersistProvider = new ObjectProvider<>() {
            @Override public @NonNull OAuthPolicyPersistencePort getObject(Object @NonNull ... args) { return _ -> false; }
            @Override public OAuthPolicyPersistencePort getIfAvailable() { return _ -> false; }
            @Override public OAuthPolicyPersistencePort getIfUnique() { return _ -> false; }
            @Override public @NonNull OAuthPolicyPersistencePort getObject() { return _ -> false; }
        };
        return new OAuthAdminService(runtime, stubRepo, falsePersistProvider, _ -> {}, tx);
    }

    private static OAuthRepository counterRepo(int activeKind, AtomicInteger mutationHits) {
        return new StubOAuthRepo() {
            @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) {
                return activeKind == 0 ? List.of("f1") : List.of();
            }
            @Override public int deleteTokenFamiliesByIds(List<String> ids) { mutationHits.incrementAndGet(); return ids.size(); }
            @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) {
                return activeKind == 1 ? List.of("a1") : List.of();
            }
            @Override public int deleteAuthCodesByIds(List<String> ids) { mutationHits.incrementAndGet(); return ids.size(); }
            @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) {
                return activeKind == 2 ? List.of("oc_dcr_client_1") : List.of();
            }
            @Override public int deleteClientById(String clientId) { mutationHits.incrementAndGet(); return 1; }
            @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) {
                return activeKind == 3 ? List.of("oc_dcr_client_2") : List.of();
            }
            @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) { mutationHits.incrementAndGet(); return 1; }
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1009")
    @Test
    @org.junit.jupiter.api.DisplayName("OAuthUriPolicy rejects encoded C1/hidden/overlong UTF-8, unsafe queries, tainted registered matches, DCR wildcards, and userinfo; OAuthRuntimePolicy enforces sub-second maxima; snapshot capture prevents mid-call URL clearing")
    void oauthUriPolicyRuntimePolicyAndSnapshotAtomicityRegressions() throws Exception {
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthRuntimePolicy allowAll = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("example.com"));
        for (String badUri : List.of(
            "https://example.com/cb/%C2%85",
            "https://example.com/cb/%E2%80%8B",
            "https://example.com/cb/%EF%BB%BF",
            "https://example.com/cb/%C0%AF",
            "https://example.com/cb/a%c0%afb",
            "https://example.com/cb?a=%00",
            "https://example.com/cb?a=%0D%0A",
            "https://example.com/cb?a=%3B",
            "https://example.com/cb?a=%252F"
        )) {
            assertThatThrownBy(() -> uriPolicy.validateRedirectUriForRegistration(badUri, OAuthRegistrationKind.MANUAL))
                .as("MANUAL must reject %s", badUri).isInstanceOf(IllegalArgumentException.class);
            assertThat(uriPolicy.isAllowedDcrRedirect(badUri, allowAll))
                .as("DCR must reject %s", badUri).isFalse();
            assertThat(uriPolicy.matchesRegisteredRedirectUri(badUri, List.of(badUri), OAuthRegistrationKind.MANUAL))
                .as("match must reject %s", badUri).isFalse();
        }
        for (String badRes : List.of(
            "https://example.com/mcp/%C2%85",
            "https://example.com/mcp/%E2%80%8B",
            "https://example.com/mcp/%C0%AF"
        )) {
            assertThatThrownBy(() -> uriPolicy.normalizeResourceUrl(badRes))
                .isInstanceOf(IllegalArgumentException.class);
        }
        for (String tainted : List.of(
            "https://example.com./cb",
            "http://0177.0.0.1:8080/cb",
            "https://evil.com%40example.com/cb"
        )) {
            assertThat(uriPolicy.matchesRegisteredRedirectUri(tainted, List.of(tainted), OAuthRegistrationKind.MANUAL))
                .as("tainted URI %s must not match even if pre-stored", tainted).isFalse();
        }
        assertThat(uriPolicy.isAllowedDcrRedirect("https://example.com/*", allowAll)).isFalse();
        assertThat(uriPolicy.isAllowedDcrRedirect("https://example.com/cb?x=/*", allowAll)).isFalse();
        assertThatThrownBy(() -> uriPolicy.originOf("https://user:pass@example.com/mcp")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uriPolicy.hostOf("https://user:pass@example.com/mcp")).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS).plusMillis(500),
            Duration.ofSeconds(OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(120), Duration.ofSeconds(300), false, 100, Duration.ofSeconds(3600)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthRuntimePolicy(
            Duration.ofSeconds(900), Duration.ofSeconds(3600),
            Duration.ofSeconds(OAuthRuntimePolicy.MAX_AUTH_CODE_TTL_SECONDS).plusNanos(999_999_999L),
            Duration.ofSeconds(300), false, 100, Duration.ofSeconds(3600)
        )).isInstanceOf(IllegalArgumentException.class);

        // Single-snapshot capture: switching OAuth OFF and clearing URLs inside repository callback must not throw 500/IllegalArgumentException
        OAuthServerSettings racingSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", null
        );
        OAuthServerSettings.KeyRingHolder ringHolder = new OAuthServerSettings.KeyRingHolder();
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        LoadedSigningKey key = toLoadedKey(new OAuthKeyId("ok_snap_race"), kp);
        ringHolder.publish(new OAuthKeyRingSnapshot(key, Map.of(key.keyId().value(), key)));
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(tools.jackson.databind.json.JsonMapper.shared());
        OAuthServerRuntime rt = new OAuthServerRuntime(racingSettings, new OAuthServerSettings.RuntimePolicyHolder(allowAll), ringHolder, uriPolicy, FIXED_CLOCK, new SecureRandom());
        OAuthClientId cid = new OAuthClientId("oc_snap_race_01");
        OAuthFamilyId snapFam = OAuthFamilyId.random();
        String jwt = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            key, "https://mcp.example", "https://mcp.example/mcp",
            new OAuthAccessTokenCodec.AccessTokenSubject(new io.github.jaeseongs95.opermand.domain.id.OwnerId("oauth:alice"), cid, snapFam, java.util.Set.of(io.github.jaeseongs95.opermand.domain.oauth.OAuthScope.MCP_TOOLS)),
            T0, T0.plusSeconds(300)
        ));
        AtomicInteger revokeFamilyCalls = new AtomicInteger();
        OAuthRepository clearingRepo = new StubOAuthRepo() {
            @Override public Optional<ClientRow> findClient(OAuthClientId clientId) {
                racingSettings.publish(new OAuthServerSettings.Snapshot(false, false, false, "", "", ""));
                return Optional.of(new ClientRow(cid, null, "Snap", List.of("https://example.com/cb"), OAuthRegistrationKind.MANUAL, OAuthClientAuthMethod.NONE, T0, "owner", null, null, null));
            }
            @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) {
                if (snapFam.equals(familyId)) {
                    return Optional.of(new TokenFamilyRow(snapFam, cid, "oauth:alice", "https://mcp.example/mcp", "mcp:tools", "owner", T0, null, T0.plusSeconds(3600), null, null, null));
                }
                return Optional.empty();
            }
            @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
                revokeFamilyCalls.incrementAndGet();
                return 1;
            }
        };
        OAuthTokenService tokenSvc = new OAuthTokenService(rt, clearingRepo, codec, _ -> {}, noopTxManager());
        assertThat(tokenSvc.revokeToken(jwt, cid.value(), null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(revokeFamilyCalls.get()).isEqualTo(1);
    }

    private static OAuthKeyBootstrapService nullDirBootstrap(LoadedSigningKey loadedActive, OAuthKeyId activeId, OAuthServerSettings.KeyRingHolder holder, PlatformTransactionManager tx) {
        OAuthServerSettings nullDirSettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, "", "", ""), null, false
        );
        holder.publish(new OAuthKeyRingSnapshot(loadedActive, Map.of(activeId.value(), loadedActive)));
        OAuthSigningKeyStore throwingStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) { throw new AssertionError("should not be called"); }
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) { throw new AssertionError("should not be called"); }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) { throw new AssertionError("should not be called"); }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) { throw new AssertionError("should not be called"); }
        };
        return new OAuthKeyBootstrapService(
            nullDirSettings, throwingStore, new StubOAuthRepo(), holder, tx, FIXED_CLOCK, new SecureRandom()
        );
    }

    private static class StubOAuthRepo implements OAuthRepository {
        private final Map<OAuthClientId, ClientRow> clients = new ConcurrentHashMap<>();

        @Override public List<SigningKeyRow> listSigningKeys() { return List.of(); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.empty(); }
        @Override public void insertSigningKey(SigningKeyRow row) {}
        @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) { return 0; }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant threshold, int limit) { return List.of(); }
        @Override public List<ClientRow> listClients() { return List.copyOf(clients.values()); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.ofNullable(clients.get(clientId)); }
        @Override public long countActiveDcrClients() { return 0; }
        @Override public void insertClient(ClientRow row) { clients.put(row.clientId(), row); }
        @Override public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int denyAllPendingHandoffs(Instant now, String deniedBy) { return 0; }
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) {
            ClientRow existing = clients.get(clientId);
            if (existing == null || existing.revokedAt() != null) return 0;
            clients.put(clientId, new ClientRow(clientId, existing.secretHash(), clientName, redirectUris, existing.registrationKind(), existing.authMethod(), existing.createdAt(), existing.createdBy(), null, null, existing.firstAuthorizedAt()));
            return 1;
        }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
            ClientRow existing = clients.get(clientId);
            if (existing == null || existing.revokedAt() != null) return 0;
            clients.put(clientId, new ClientRow(clientId, existing.secretHash(), existing.clientName(), existing.redirectUris(), existing.registrationKind(), existing.authMethod(), existing.createdAt(), existing.createdBy(), revokedAt, revokedBy, existing.firstAuthorizedAt()));
            return 1;
        }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return 0; }
        @Override public void insertHandoff(AuthCodeRow row) {}
        @Override public long countPendingHandoffs(Instant now) { return 0; }
        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) { return 0; }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) { return List.of(); }
        @Override public boolean existsUnconsumedHandoff(String handoffHash, Instant now) { return false; }
        @Override public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) { return Optional.empty(); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) { return Optional.empty(); }
        @Override public int consumeHandoffDenied(String handoffHash, Instant handedOffAt, String deniedBy) { return 0; }
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant handedOffAt, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) { return 0; }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) { return Optional.empty(); }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant consumedAt, OAuthFamilyId familyId) { return 0; }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteAuthCodesByIds(List<String> ids) { return 0; }
        @Override public void insertTokenFamily(TokenFamilyRow row) {}
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) { return Optional.empty(); }
        @Override public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) { return false; }
        @Override public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) { return List.of(); }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant expiresAt) { return 0; }
        @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return 0; }
        @Override public void insertRefreshToken(RefreshTokenRow row) {}
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.empty(); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant rotatedAt) { return 0; }
        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteRefreshTokensByHashes(List<String> tokenHashes) { return 0; }
    }
}
