package io.github.jaeseongs95.opermand.app.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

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

class OAuthBoundaryCoverageTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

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
    }

    @Test
    void oauthPrunerRespectsSettingsAndReapGateAndLogsNonEmptySummary() {
        OAuthServerSettings disabledSettings = new OAuthServerSettings(
            false, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", Path.of("/tmp/unused")
        );
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", Path.of("/tmp/unused")
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        AtomicInteger pruneCalls = new AtomicInteger();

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
        OAuthPruneService pruneService = new OAuthPruneService(
            stubRepo, enabledSettings, noopKeyStore, bootstrapService, noopTxManager(), FIXED_CLOCK
        );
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

    @Test
    void oauthAdminServiceCoversValidationErrorAndPersistenceBranches() {
        StubOAuthRepo repo = new StubOAuthRepo();
        OAuthServerSettings settings = new OAuthServerSettings(
            true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize",
            "https://mcp.example/mcp", Path.of("/tmp/unused")
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime runtime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        AuditLog audit = event -> {};

        // Null provider -> persistedToEnv = false
        OAuthAdminService serviceNoPersist = new OAuthAdminService(runtime, repo, null, audit, noopTxManager());
        OAuthRuntimePolicy updated = new OAuthRuntimePolicy(
            Duration.ofSeconds(600), Duration.ofSeconds(3600), Duration.ofSeconds(90),
            Duration.ofSeconds(180), true, 10, Duration.ofSeconds(7200)
        );
        assertThat(serviceNoPersist.updateRuntimePolicy(updated, "owner")).isFalse();
        assertThat(policyHolder.current()).isEqualTo(updated);

        // Provider returning true -> persistedToEnv = true
        ObjectProvider<OAuthPolicyPersistencePort> provider = new SimpleProvider<>(p -> true);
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

    @Test
    void posixPrivateStorageValidatesOwnerOnlyModesUidMismatchAndFallback(@TempDir Path tempDir) throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("privdir"));
        Path file = Files.writeString(dir.resolve("key.ed25519"), "secret");

        var mode = new java.util.concurrent.atomic.AtomicReference<>(PosixFilePermissions.fromString("rwx------"));
        PosixPrivateStorage simulatedPosix = new PosixPrivateStorage(path -> mode.get(), path -> 1000, path -> 1000);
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
            path -> PosixFilePermissions.fromString("rw-------"),
            path -> -99999,
            path -> 1000
        );
        assertThatThrownBy(() -> mismatchedUidStorage.verifyOwnerOnly(file)).isInstanceOf(UnsafeStorageException.class);

        // UnsupportedOperationException from UidReader falls back to owner-name match (succeeds for own file on any OS)
        PosixPrivateStorage fallbackStorage = new PosixPrivateStorage(
            path -> PosixFilePermissions.fromString("rw-------"),
            path -> { throw new UnsupportedOperationException("no unix:uid"); }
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

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    private record SimpleProvider<T>(T value) implements ObjectProvider<T> {
        @Override public T getObject(Object... args) { return value; }
        @Override public T getIfAvailable() { return value; }
        @Override public T getIfUnique() { return value; }
        @Override public T getObject() { return value; }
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
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) {
            ClientRow existing = clients.get(clientId);
            if (existing == null || existing.revokedAt() != null) return 0;
            clients.put(clientId, new ClientRow(clientId, existing.secretHash(), clientName, redirectUris, existing.registrationKind(), existing.authMethod(), existing.createdAt(), existing.createdBy(), null, null));
            return 1;
        }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
            ClientRow existing = clients.get(clientId);
            if (existing == null || existing.revokedAt() != null) return 0;
            clients.put(clientId, new ClientRow(clientId, existing.secretHash(), existing.clientName(), existing.redirectUris(), existing.registrationKind(), existing.authMethod(), existing.createdAt(), existing.createdBy(), revokedAt, revokedBy));
            return 1;
        }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return 0; }
        @Override public void insertHandoff(AuthCodeRow row) {}
        @Override public long countPendingHandoffs(Instant now) { return 0; }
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
