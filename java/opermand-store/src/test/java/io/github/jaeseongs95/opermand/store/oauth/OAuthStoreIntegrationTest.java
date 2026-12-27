package io.github.jaeseongs95.opermand.store.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokens;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
@StoreTest
class OAuthStoreIntegrationTest {

    private final JdbcOAuthRepository repository;
    private final NamedParameterJdbcTemplate jdbc;
    private final UtcTimestamps timestamps;

    OAuthStoreIntegrationTest(NamedParameterJdbcTemplate jdbc, UtcTimestamps timestamps, javax.sql.DataSource dataSource) {
        this.jdbc = jdbc;
        this.timestamps = timestamps;
        this.repository = new JdbcOAuthRepository(jdbc, timestamps, JsonMapper.builder().build(), new io.github.jaeseongs95.opermand.store.sql.SqlBuilder(dataSource));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0540")
    @Test
    void fileSigningKeyStorePersistsLoadsDeletesAndRejectsSymlinks(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        Path keyDir = tempDir.resolve("oauth-keys");
        OAuthKeyId keyId = new OAuthKeyId("ok_store_test_1");

        LoadedSigningKey generated = store.generateAndSaveKey(keyDir, keyId);
        assertThat(generated.keyId()).isEqualTo(keyId);
        assertThat(generated.rawPublicKeyBase64Url()).isNotBlank();

        // Duplicate key generation for the same keyId must fail closed instead of overwriting or leaving temp files
        String originalContent = Files.readString(keyDir.resolve(keyId.value() + ".ed25519"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> store.generateAndSaveKey(keyDir, keyId))
            .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(Files.readString(keyDir.resolve(keyId.value() + ".ed25519"), StandardCharsets.UTF_8)).isEqualTo(originalContent);
        try (var list = Files.list(keyDir)) {
            assertThat(list.map(p -> p.getFileName().toString()).toList()).containsExactly(keyId.value() + ".ed25519");
        }

        Map<String, LoadedSigningKey> loaded = store.loadAllKeys(keyDir);
        assertThat(loaded).containsKey(keyId.value());
        assertThat(loaded.get(keyId.value()).rawPublicKeyBase64Url()).isEqualTo(generated.rawPublicKeyBase64Url());

        // Valid 2-line Ed25519 key padded to exact 16,384-byte limit loads cleanly; 16,385 bytes must fail on size bound
        Path boundaryDir = tempDir.resolve("size-boundary-keys");
        store.ensureSafeDirectory(boundaryDir);
        String validTwoLines = originalContent.trim() + "\n";
        int exactPad = 16_384 - validTwoLines.getBytes(StandardCharsets.UTF_8).length;
        Path exactLimitKey = boundaryDir.resolve("ok_exact_limit.ed25519");
        try (var ch = privateStorages.open(exactLimitKey, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, " ".repeat(exactPad) + validTwoLines);
        }
        assertThat(store.loadAllKeys(boundaryDir)).containsOnlyKeys("ok_exact_limit");
        Files.deleteIfExists(exactLimitKey);

        Path overLimitKey = boundaryDir.resolve("ok_over_limit.ed25519");
        try (var ch = privateStorages.open(overLimitKey, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, " ".repeat(exactPad + 1) + validTwoLines);
        }
        assertThatThrownBy(() -> store.loadAllKeys(boundaryDir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("size");
        Files.deleteIfExists(overLimitKey);

        // Corrupted key file formats (empty, missing newline, 3 lines, CRLF blank lines, invalid Base64, non-Ed25519 PKCS#8) must be refused
        var rsaPair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        String rsaLines = Base64.getEncoder().encodeToString(rsaPair.getPrivate().getEncoded()) + "\r\n"
            + Base64.getEncoder().encodeToString(rsaPair.getPublic().getEncoded()) + "\r\n";

        Path badKey = keyDir.resolve("ok_bad_fmt.ed25519");
        for (String badContent : List.of(
            "",
            "singlelineonly",
            "line1\nline2\nline3",
            " \t\r\nline2",
            "line1\r\n \t ",
            "%%%not_base64%%%\n%%%not_base64%%%",
            "AAAA\nBBBB",
            rsaLines
        )) {
            Files.deleteIfExists(badKey);
            try (var ch = privateStorages.open(badKey, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                writeFully(ch, badContent);
            }
            assertThatThrownBy(() -> store.loadAllKeys(keyDir)).isInstanceOf(UnsafeStorageException.class);
        }
        Files.deleteIfExists(badKey);

        // Failure during post-write verification must not leave orphan .ed25519 or temp files behind
        Path orphanDir = tempDir.resolve("orphan-check-keys");
        store.ensureSafeDirectory(orphanDir);
        AtomicBoolean failOnFileCheck = new AtomicBoolean(true);
        java.nio.file.FileStore orphanFileStore = Files.getFileStore(orphanDir);
        PrivateStorage delegate = Stream.of(new PosixPrivateStorage(), new AclPrivateStorage())
            .filter(s -> s.supports(orphanFileStore))
            .findFirst()
            .orElseThrow();
        FileOAuthSigningKeyStore failingStore = createFailingVerifyStore(delegate, failOnFileCheck);
        assertThatThrownBy(() -> failingStore.generateAndSaveKey(orphanDir, new OAuthKeyId("ok_orphan_1")))
            .isInstanceOf(UnsafeStorageException.class);
        try (var list = Files.list(orphanDir)) {
            assertThat(list.toList()).isEmpty();
        }

        // Raw Ed25519 X.509 SPKI extractor boundary checks (null, wrong length, wrong ASN.1 header)
        assertThatThrownBy(() -> FileOAuthSigningKeyStore.extractRawEd25519PublicKeyBase64Url(null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FileOAuthSigningKeyStore.extractRawEd25519PublicKeyBase64Url(new byte[10]))
            .isInstanceOf(IllegalArgumentException.class);
        byte[] wrongHeader = new byte[44];
        wrongHeader[0] = 0x31;
        assertThatThrownBy(() -> FileOAuthSigningKeyStore.extractRawEd25519PublicKeyBase64Url(wrongHeader))
            .isInstanceOf(IllegalArgumentException.class);

        // Delete existing key file cleanly, and deleting an already-absent key file is an idempotent no-op
        store.deleteKeyFileIfExists(keyDir, keyId);
        assertThat(Files.exists(keyDir.resolve(keyId.value() + ".ed25519"))).isFalse();
        store.deleteKeyFileIfExists(keyDir, keyId);
        assertThat(store.loadAllKeys(keyDir)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0541")
    @Test
    void jdbcOAuthRepositorySupportsFullLifecycleAndPruning() {
        Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant t2 = t0.plusSeconds(3600);

        // 1. Clients
        OAuthClientId manualId = new OAuthClientId("oc_manual_repo_1");
        OAuthClientId dcrId = new OAuthClientId("oc_dcr_repo_1");
        OAuthClientId dcrUnused2 = new OAuthClientId("oc_dcr_repo_2");
        repository.insertClient(new ClientRow(
            manualId, OAuthTokens.sha256Hex("secret-1"), "Manual One",
            List.of("https://client.example/cb"), OAuthRegistrationKind.MANUAL,
            OAuthClientAuthMethod.CLIENT_SECRET_POST, t0, "owner", null, null, null
        ));
        repository.insertClient(new ClientRow(
            dcrId, null, "DCR One",
            List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
            OAuthClientAuthMethod.NONE, t0, "dcr", null, null, null
        ));
        repository.insertClient(new ClientRow(
            dcrUnused2, null, "DCR Two",
            List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
            OAuthClientAuthMethod.NONE, t0, "dcr", null, null, null
        ));

        assertThat(repository.findClient(manualId)).isPresent();
        assertThat(repository.listClients()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(repository.countActiveDcrClients()).isEqualTo(2);
        assertThat(repository.updateManualClient(manualId, "Manual Updated", List.of("https://client.example/cb2"))).isEqualTo(1);
        assertThat(repository.updateManualClient(dcrId, "Cannot Edit DCR", List.of("http://127.0.0.1/cb"))).isZero();

        // 2. Auth code handoff -> issue code -> consume + denied handoff path
        OAuthAuthCodeId codeId = OAuthAuthCodeId.random();
        String handoffHash = OAuthTokens.sha256Hex("handoff-raw");
        String codeHash = OAuthTokens.sha256Hex("code-raw");
        repository.insertHandoff(new AuthCodeRow(
            codeId, handoffHash, null, manualId, null, null,
            "https://client.example/cb2", "st1", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "https://mcp.example/mcp", "mcp:tools offline_access",
            t0, t1, null, null, null, null
        ));
        assertThat(repository.countPendingHandoffs(t0)).isEqualTo(1);
        assertThat(repository.countPendingHandoffsByClient(manualId, t0)).isEqualTo(1);
        assertThat(repository.countPendingHandoffsByClient(dcrId, t0)).isZero();
        assertThat(repository.countPendingHandoffsByClient(manualId, t1)).as("expired handoffs are not pending").isZero();

        // Unused DCR clients: DCR only, created before the cutoff, no live or used handoff, no token family.
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0.minusSeconds(1), t0, 10)).isEmpty();
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t0, 10)).containsExactly(dcrId.value(), dcrUnused2.value());
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t0, 1)).containsExactly(dcrId.value());
        String dcrHandoffHash = OAuthTokens.sha256Hex("dcr-handoff-raw");
        repository.insertHandoff(new AuthCodeRow(
            OAuthAuthCodeId.random(), dcrHandoffHash, null, dcrUnused2, null, null,
            "http://127.0.0.1/cb", "st-dcr", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "https://mcp.example/mcp", "mcp:tools",
            t0, t1, null, null, null, null
        ));
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t0, 10))
            .as("a live pending handoff keeps the client")
            .containsExactly(dcrId.value());
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t1, 10))
            .as("an expired, never approved handoff does not")
            .containsExactly(dcrId.value(), dcrUnused2.value());
        assertThat(repository.existsUnconsumedHandoff(handoffHash, t0)).isTrue();
        assertThat(repository.existsUnconsumedHandoff("missing-hash", t0)).isFalse();
        assertThat(repository.findAuthCodeByHandoffHash(handoffHash)).isPresent();
        assertThat(repository.findAuthCodeById(codeId)).isPresent();

        assertThat(repository.consumeHandoffAndIssueCode(handoffHash, t0, codeHash, "oauth:u1", "owner", t1)).isEqualTo(1);
        assertThat(repository.consumeHandoffAndIssueCode(handoffHash, t0, codeHash, "oauth:u1", "owner", t1)).isZero();
        assertThat(repository.findAuthCodeByCodeHash(codeHash)).isPresent();

        // Denied handoff path
        OAuthAuthCodeId deniedCodeId = OAuthAuthCodeId.random();
        String deniedHandoffHash = OAuthTokens.sha256Hex("handoff-denied");
        repository.insertHandoff(new AuthCodeRow(
            deniedCodeId, deniedHandoffHash, null, manualId, null, null,
            "https://client.example/cb2", "st2", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "https://mcp.example/mcp", "mcp:tools",
            t0, t1, null, null, null, null
        ));
        assertThat(repository.consumeHandoffDenied(deniedHandoffHash, t0, "owner")).isEqualTo(1);
        assertThat(repository.consumeHandoffDenied(deniedHandoffHash, t0, "owner")).isZero();

        OAuthFamilyId famId = OAuthFamilyId.random();
        assertThat(repository.consumeAuthCode(codeId, t0, famId)).isEqualTo(1);
        assertThat(repository.consumeAuthCode(codeId, t0, famId)).isZero();

        // 3. Token family + refresh token rotation + revocation
        repository.insertTokenFamily(new TokenFamilyRow(
            famId, manualId, "oauth:u1", "https://mcp.example/mcp",
            "mcp:tools offline_access", "owner", t0, null, t2, null, null, null
        ));
        assertThat(repository.findTokenFamily(famId)).isPresent();
        assertThat(repository.isTokenFamilyActive(famId, t0)).isTrue();
        assertThat(repository.listActiveTokenFamilies(t0)).extracting(TokenFamilyRow::familyId).contains(famId);

        String rt1Hash = OAuthTokens.sha256Hex("ort_1");
        repository.insertRefreshToken(new RefreshTokenRow(rt1Hash, famId, t0, null));
        assertThat(repository.rotateRefreshTokenIfActive(rt1Hash, t1)).isEqualTo(1);
        assertThat(repository.rotateRefreshTokenIfActive(rt1Hash, t1)).isZero();
        assertThat(repository.findRefreshToken(rt1Hash)).get().extracting(RefreshTokenRow::rotatedAt).isEqualTo(t1);
        repository.updateTokenFamilyRefreshed(famId, t1, t2.plusSeconds(3600));

        assertThat(repository.revokeTokenFamily(famId, t1, "owner", OAuthRevocationReason.OWNER_REVOKED)).isEqualTo(1);
        assertThat(repository.findTokenFamily(famId)).get()
            .extracting(TokenFamilyRow::revocationReason)
            .isEqualTo(OAuthRevocationReason.OWNER_REVOKED);
        assertThat(repository.isTokenFamilyActive(famId, t1)).isFalse();

        // Insert an already-revoked family to exercise non-null revocationReason write path
        OAuthFamilyId preRevokedFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(
            preRevokedFam, manualId, "oauth:u2", "https://mcp.example/mcp",
            "mcp:tools", "owner", t0, t1, t2, t1, "owner", OAuthRevocationReason.CLIENT_REVOKED
        ));
        assertThat(repository.findTokenFamily(preRevokedFam)).isPresent();

        // Revoke client cascades
        assertThat(repository.revokeClient(manualId, t1, "owner")).isEqualTo(1);
        assertThat(repository.revokeTokenFamiliesByClient(manualId, t1, "owner", OAuthRevocationReason.CLIENT_REVOKED)).isZero();

        // 4. Signing keys + force-retire + prune + limit boundaries
        OAuthKeyId k1 = new OAuthKeyId("ok_k1");
        OAuthKeyId k2 = new OAuthKeyId("ok_k2");
        OAuthKeyId k3 = new OAuthKeyId("ok_k3");
        repository.insertSigningKey(new SigningKeyRow(k1, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", OAuthKeyState.ACTIVE, t0, null, null));
        assertThat(repository.listSigningKeys()).hasSize(1);
        assertThat(repository.findSigningKey(k1)).isPresent();
        assertThat(repository.markSigningKeyVerifyOnly(k1, t0)).isEqualTo(1);
        repository.insertSigningKey(new SigningKeyRow(k2, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB", OAuthKeyState.ACTIVE, t0, null, null));
        assertThat(repository.findVerifyOnlyKeysReadyToRetire(t1, 0)).isEmpty();
        assertThat(repository.findVerifyOnlyKeysReadyToRetire(t1, 10)).contains(k1);
        assertThat(repository.markSigningKeyRetired(k1, t1)).isEqualTo(1);

        // Force-retire from ACTIVE and insert VERIFY_ONLY directly
        assertThat(repository.markSigningKeyForceRetired(k2, t1)).isEqualTo(1);
        assertThat(repository.markSigningKeyForceRetired(k2, t1)).isZero();
        repository.insertSigningKey(new SigningKeyRow(k3, "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC", OAuthKeyState.VERIFY_ONLY, t0, t0, null));
        assertThat(repository.findSigningKey(k3)).get().extracting(SigningKeyRow::state).isEqualTo(OAuthKeyState.VERIFY_ONLY);

        // Empty batch deletes return 0 without hitting DB syntax errors
        assertThat(repository.deleteRefreshTokensByHashes(List.of())).isZero();
        assertThat(repository.deleteTokenFamiliesByIds(List.of())).isZero();
        assertThat(repository.deleteAuthCodesByIds(List.of())).isZero();

        // Prune expired rows (refresh tokens -> families -> auth codes -> unused DCR clients with limit cap)
        Instant cutoff = t2.plusSeconds(7200);
        List<String> rtHashes = repository.findPrunableRefreshTokenHashes(cutoff, 50);
        assertThat(rtHashes).contains(rt1Hash);
        assertThat(repository.deleteRefreshTokensByHashes(rtHashes)).isGreaterThanOrEqualTo(1);

        assertThat(repository.findPrunableTokenFamilyIds(cutoff, 1)).hasSize(1);
        List<String> famIds = repository.findPrunableTokenFamilyIds(cutoff, 50);
        assertThat(famIds).contains(famId.value(), preRevokedFam.value());
        assertThat(repository.deleteTokenFamiliesByIds(famIds)).isGreaterThanOrEqualTo(2);

        List<String> codeIds = repository.findPrunableAuthCodeIds(cutoff, 50);
        assertThat(codeIds).contains(codeId.value(), deniedCodeId.value());
        assertThat(repository.deleteAuthCodesByIds(codeIds)).isGreaterThanOrEqualTo(2);

        // Active (unrevoked) DCR clients are never directly deleted by retention prune.
        assertThat(repository.findPrunableUnusedDcrClientIds(cutoff, 50)).isEmpty();
        assertThat(repository.revokeClient(dcrId, t1, "system:dcr-unused")).isEqualTo(1);
        assertThat(repository.revokeClient(dcrUnused2, t1, "system:dcr-unused")).isEqualTo(1);
        assertThat(repository.findPrunableUnusedDcrClientIds(t1.minusSeconds(1), 50)).isEmpty();
        assertThat(repository.findPrunableUnusedDcrClientIds(cutoff, 1)).hasSize(1);
        List<String> unusedDcr = repository.findPrunableUnusedDcrClientIds(cutoff, 50);
        assertThat(unusedDcr).contains(dcrId.value(), dcrUnused2.value());
        assertThat(repository.deleteClientById(dcrId.value())).isEqualTo(1);
        assertThat(repository.findClient(dcrId)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0542")
    @Test
    void firstAuthorizedAtAndInvalidateAllUnconsumedAuthCodesPreserveUsedDcrClients() {
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant t2 = t0.plusSeconds(3600);
        OAuthClientId usedDcr = new OAuthClientId("oc_dcr_used_keep");
        OAuthClientId neverUsedDcr = new OAuthClientId("oc_dcr_never_del");
        repository.insertClient(new ClientRow(
            usedDcr, null, "Used DCR", List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
            OAuthClientAuthMethod.NONE, t0, "dcr", null, null, null
        ));
        repository.insertClient(new ClientRow(
            neverUsedDcr, null, "Never Used DCR", List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
            OAuthClientAuthMethod.NONE, t0, "dcr", null, null, null
        ));

        assertThat(repository.findClient(usedDcr).orElseThrow().firstAuthorizedAt()).isNull();
        assertThat(repository.markClientAuthorizedIfFirst(usedDcr, t1)).isEqualTo(1);
        assertThat(repository.markClientAuthorizedIfFirst(usedDcr, t2)).isZero();
        assertThat(repository.findClient(usedDcr).orElseThrow().firstAuthorizedAt()).isEqualTo(t1);

        // invalidateAllUnconsumedAuthCodes marks only issued, unconsumed codes and leaves pending handoffs & consumed codes intact.
        AuthCodeRow pendingRow = handoff(OAuthTokens.sha256Hex("inv-pending"), usedDcr, t0, t2);
        AuthCodeRow issuedRow = handoff(OAuthTokens.sha256Hex("inv-issued"), usedDcr, t0, t2);
        AuthCodeRow consumedRow = handoff(OAuthTokens.sha256Hex("inv-consumed"), usedDcr, t0, t2);
        repository.insertHandoff(pendingRow);
        repository.insertHandoff(issuedRow);
        repository.insertHandoff(consumedRow);
        assertThat(repository.consumeHandoffAndIssueCode(issuedRow.handoffHash(), t0, OAuthTokens.sha256Hex("inv-code-1"), "oauth:u1", "owner", t2)).isEqualTo(1);
        assertThat(repository.consumeHandoffAndIssueCode(consumedRow.handoffHash(), t0, OAuthTokens.sha256Hex("inv-code-2"), "oauth:u1", "owner", t2)).isEqualTo(1);
        assertThat(repository.consumeAuthCode(consumedRow.id(), t1, OAuthFamilyId.random())).isEqualTo(1);

        Instant invalidateAt = t1.plusSeconds(10);
        assertThat(repository.invalidateAllUnconsumedAuthCodes(invalidateAt)).isEqualTo(1);
        assertThat(repository.invalidateAllUnconsumedAuthCodes(t2)).isZero();
        assertThat(repository.findAuthCodeById(issuedRow.id()).orElseThrow().consumedAt()).isEqualTo(invalidateAt);
        assertThat(repository.consumeAuthCode(issuedRow.id(), invalidateAt.plusSeconds(5), OAuthFamilyId.random())).isZero();
        assertThat(repository.findAuthCodeById(pendingRow.id()).orElseThrow().consumedAt()).isNull();
        assertThat(repository.findAuthCodeById(consumedRow.id()).orElseThrow().consumedAt()).isEqualTo(t1);

        // Remove all auth codes for usedDcr (simulating retention prune) -> first_authorized_at still protects usedDcr from revoke & delete.
        assertThat(repository.deleteAuthCodesByIds(List.of(pendingRow.id().value(), issuedRow.id().value(), consumedRow.id().value()))).isEqualTo(3);
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t2, t2, 50))
            .contains(neverUsedDcr.value())
            .doesNotContain(usedDcr.value());

        assertThat(repository.revokeUnusedDcrClient(usedDcr, t1, "system:dcr-unused")).isZero();
        assertThat(repository.revokeUnusedDcrClient(neverUsedDcr, t1, "system:dcr-unused")).isEqualTo(1);
        assertThat(repository.revokeUnusedDcrClient(neverUsedDcr, t1, "system:dcr-unused")).isZero();
        assertThat(repository.revokeClient(usedDcr, t1, "owner")).isEqualTo(1);
        assertThat(repository.findPrunableUnusedDcrClientIds(t2, 50))
            .contains(neverUsedDcr.value())
            .doesNotContain(usedDcr.value());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0543")
    @Test
    void adminControlBulkActionsDenyLivePendingConsentsAndRevokeEveryLiveFamily() {
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant t2 = t0.plusSeconds(3600);
        OAuthClientId dcrDenied = new OAuthClientId("oc_dcr_control_1");
        OAuthClientId dcrCoded = new OAuthClientId("oc_dcr_control_2");
        for (OAuthClientId id : List.of(dcrDenied, dcrCoded)) {
            repository.insertClient(new ClientRow(
                id, null, "DCR " + id.value(), List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
                OAuthClientAuthMethod.NONE, t0, "dcr", null, null, null
            ));
        }
        String liveHash = OAuthTokens.sha256Hex("control-live");
        String expiredHash = OAuthTokens.sha256Hex("control-expired");
        String codedHash = OAuthTokens.sha256Hex("control-coded");
        repository.insertHandoff(handoff(liveHash, dcrDenied, t0, t1));
        repository.insertHandoff(handoff(expiredHash, dcrDenied, t0.minusSeconds(120), t0.minusSeconds(60)));
        repository.insertHandoff(handoff(codedHash, dcrCoded, t0, t1));
        assertThat(repository.consumeHandoffAndIssueCode(codedHash, t0, OAuthTokens.sha256Hex("control-code"), "oauth:u1", "owner", t1)).isEqualTo(1);
        assertThat(repository.countPendingHandoffs(t0)).isEqualTo(1);
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t0, 10)).as("a live pending consent keeps the client").isEmpty();

        assertThat(repository.denyAllPendingHandoffs(t0, "owner")).as("only the live, unconsumed handoff").isEqualTo(1);
        assertThat(repository.denyAllPendingHandoffs(t0, "owner")).isZero();
        assertThat(repository.countPendingHandoffs(t0)).isZero();
        assertThat(repository.existsUnconsumedHandoff(liveHash, t0)).isFalse();
        assertThat(repository.findAuthCodeByHandoffHash(liveHash).orElseThrow().approvedBy()).isEqualTo("owner");
        assertThat(repository.findUnusedDcrClientIdsToRevoke(t0, t0, 10))
            .as("a denied consent is not use, an issued code is")
            .containsExactly(dcrDenied.value());

        // Exact-millisecond boundary (handoff_expires_at == now) is also denied, while strictly expired rows stay excluded
        String exactBoundaryHash = OAuthTokens.sha256Hex("control-exact-boundary");
        repository.insertHandoff(handoff(exactBoundaryHash, dcrDenied, t0.minusSeconds(60), t0));
        assertThat(repository.denyAllPendingHandoffs(t0, "owner")).isEqualTo(1);
        assertThat(repository.findAuthCodeByHandoffHash(exactBoundaryHash).orElseThrow().handedOffAt()).isEqualTo(t0);

        OAuthFamilyId live1 = OAuthFamilyId.random();
        OAuthFamilyId live2 = OAuthFamilyId.random();
        OAuthFamilyId already = OAuthFamilyId.random();
        for (OAuthFamilyId id : List.of(live1, live2, already)) {
            repository.insertTokenFamily(new TokenFamilyRow(
                id, dcrCoded, "oauth:u1", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, t2, null, null, null
            ));
        }
        assertThat(repository.revokeTokenFamily(already, t0, "client", OAuthRevocationReason.CLIENT_REVOKED)).isEqualTo(1);
        assertThat(repository.revokeAllTokenFamilies(t1, "owner", OAuthRevocationReason.OWNER_REVOKED)).isEqualTo(2);
        assertThat(repository.revokeAllTokenFamilies(t1, "owner", OAuthRevocationReason.OWNER_REVOKED)).isZero();
        assertThat(repository.listActiveTokenFamilies(t1)).isEmpty();
        assertThat(repository.findTokenFamily(live1).orElseThrow().revocationReason()).isEqualTo(OAuthRevocationReason.OWNER_REVOKED);
        assertThat(repository.findTokenFamily(already).orElseThrow().revocationReason()).isEqualTo(OAuthRevocationReason.CLIENT_REVOKED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0544")
    @Test
    void perClientRevocationSweepsHandoffsAndAuthCodesAndDbQueriesRejectRevokedClients() {
        Instant t0 = Instant.parse("2026-12-12T11:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant t2 = t0.plusSeconds(3600);
        OAuthClientId targetClient = new OAuthClientId("oc_client_rev_target");
        OAuthClientId siblingClient = new OAuthClientId("oc_client_rev_sibling");
        for (OAuthClientId id : List.of(targetClient, siblingClient)) {
            repository.insertClient(new ClientRow(
                id, null, "Client " + id.value(), List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.MANUAL,
                OAuthClientAuthMethod.NONE, t0, "owner", null, null, null
            ));
        }
        String targetPendingHash = OAuthTokens.sha256Hex("target-pending");
        String targetBoundaryHash = OAuthTokens.sha256Hex("target-boundary");
        String targetIssuedHandoff = OAuthTokens.sha256Hex("target-issued-handoff");
        String targetCodeHash = OAuthTokens.sha256Hex("target-code");
        String siblingPendingHash = OAuthTokens.sha256Hex("sibling-pending");
        String siblingIssuedHandoff = OAuthTokens.sha256Hex("sibling-issued-handoff");
        String siblingCodeHash = OAuthTokens.sha256Hex("sibling-code");

        AuthCodeRow targetPending = handoff(targetPendingHash, targetClient, t0, t1);
        AuthCodeRow targetBoundary = handoff(targetBoundaryHash, targetClient, t0.minusSeconds(60), t0);
        AuthCodeRow targetIssued = handoff(targetIssuedHandoff, targetClient, t0, t1);
        AuthCodeRow siblingPending = handoff(siblingPendingHash, siblingClient, t0, t1);
        AuthCodeRow siblingIssued = handoff(siblingIssuedHandoff, siblingClient, t0, t1);
        repository.insertHandoff(targetPending);
        repository.insertHandoff(targetBoundary);
        repository.insertHandoff(targetIssued);
        repository.insertHandoff(siblingPending);
        repository.insertHandoff(siblingIssued);
        assertThat(repository.consumeHandoffAndIssueCode(targetIssuedHandoff, t0, targetCodeHash, "oauth:u1", "owner", t1)).isEqualTo(1);
        assertThat(repository.consumeHandoffAndIssueCode(siblingIssuedHandoff, t0, siblingCodeHash, "oauth:u1", "owner", t1)).isEqualTo(1);

        assertThat(repository.denyPendingHandoffsByClient(targetClient, t0, "owner")).isEqualTo(2);
        assertThat(repository.invalidateUnconsumedAuthCodesByClient(targetClient, t0)).isEqualTo(1);
        assertThat(repository.existsUnconsumedHandoff(siblingPendingHash, t0)).isTrue();
        assertThat(repository.findAuthCodeByCodeHash(siblingCodeHash).orElseThrow().consumedAt()).isNull();

        // Even if a family or handoff/code existed before revocation, revoking the client disables all DB-layer operations for that client
        OAuthFamilyId siblingFamily = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(
            siblingFamily, siblingClient, "oauth:u1", "https://mcp.example/mcp", "mcp:tools offline_access",
            "owner", t0, null, t2, null, null, null
        ));
        String siblingRtHash = OAuthTokens.sha256Hex("sibling-rt");
        repository.insertRefreshToken(new RefreshTokenRow(siblingRtHash, siblingFamily, t0, null));
        assertThat(repository.isTokenFamilyActive(siblingFamily, t0)).isTrue();
        assertThat(repository.revokeClient(siblingClient, t0, "owner")).isEqualTo(1);
        assertThat(repository.consumeHandoffAndIssueCode(siblingPendingHash, t0, OAuthTokens.sha256Hex("blocked-code"), "oauth:u1", "owner", t1)).isZero();
        assertThat(repository.consumeAuthCode(siblingIssued.id(), t0, OAuthFamilyId.random())).isZero();
        assertThat(repository.isTokenFamilyActive(siblingFamily, t0)).isFalse();
        assertThat(repository.listActiveTokenFamilies(t0)).extracting(TokenFamilyRow::familyId).doesNotContain(siblingFamily);
        assertThat(repository.updateTokenFamilyRefreshed(siblingFamily, t0, t2)).isZero();
        assertThat(repository.rotateRefreshTokenIfActive(siblingRtHash, t0)).isZero();
    }

    private static void writeFully(FileChannel channel, String content) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
        while (buffer.hasRemaining()) {
            assertThat(channel.write(buffer)).isPositive();
        }
    }

    private static AuthCodeRow handoff(String handoffHash, OAuthClientId clientId, Instant issuedAt, Instant expiresAt) {
        return new AuthCodeRow(
            OAuthAuthCodeId.random(), handoffHash, null, clientId, null, null,
            "http://127.0.0.1/cb", "st", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "https://mcp.example/mcp", "mcp:tools",
            issuedAt, expiresAt, null, null, null, null
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0545")
    @Test
    void fileSigningKeyStoreRejectsAllUncAndDevicePathForms(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        OAuthKeyId keyId = new OAuthKeyId("ok_unc_check_1");

        for (String forbiddenRaw : List.of(
            "\\\\evil.example\\share\\keys",
            "//evil.example/share/keys",
            "\\/evil.example/share/keys",
            "/\\evil.example/share/keys",
            "\\\\?\\C:\\keys",
            "\\\\.\\NUL",
            "NUL",
            "CON ",
            "AUX.txt",
            "C:relative-oauth-keys"
        )) {
            Path syntheticUncPath = (Path) java.lang.reflect.Proxy.newProxyInstance(
                Path.class.getClassLoader(),
                new Class<?>[]{Path.class},
                (_, method, _) -> {
                    if ("toString".equals(method.getName())) {
                        return forbiddenRaw;
                    }
                    if ("getRoot".equals(method.getName())) {
                        return null;
                    }
                    throw new AssertionError("Forbidden path reached Path." + method.getName() + "() without pre-I/O lexical rejection: " + forbiddenRaw);
                }
            );
            assertThatThrownBy(() -> store.ensureSafeDirectory(syntheticUncPath))
                .as("ensureSafeDirectory must refuse %s before OS I/O", forbiddenRaw)
                .isInstanceOf(UnsafeStorageException.class)
                .hasMessageContaining("UNC network share");
            assertThatThrownBy(() -> store.loadAllKeys(syntheticUncPath))
                .as("loadAllKeys must refuse %s before OS I/O", forbiddenRaw)
                .isInstanceOf(UnsafeStorageException.class)
                .hasMessageContaining("UNC network share");
            assertThatThrownBy(() -> store.generateAndSaveKey(syntheticUncPath, keyId))
                .as("generateAndSaveKey must refuse %s before OS I/O", forbiddenRaw)
                .isInstanceOf(UnsafeStorageException.class)
                .hasMessageContaining("UNC network share");
            assertThatThrownBy(() -> store.deleteKeyFileIfExists(syntheticUncPath, keyId))
                .as("deleteKeyFileIfExists must refuse %s before OS I/O", forbiddenRaw)
                .isInstanceOf(UnsafeStorageException.class)
                .hasMessageContaining("UNC network share");
        }

        // File formatting edge cases: non-.key ignored, CRLF + leading/trailing whitespace accepted, 0-byte / 3-line / blank line0 rejected
        Path keyDir = tempDir.resolve("format-keys");
        var validKey = store.generateAndSaveKey(keyDir, new OAuthKeyId("ok_valid_fmt"));
        Path validFile = keyDir.resolve("ok_valid_fmt.ed25519");
        String[] twoLines = Files.readString(validFile, StandardCharsets.UTF_8).trim().split("\\R");
        Files.writeString(validFile, "  \t" + twoLines[0] + " \r\n  " + twoLines[1] + "  \r\n", StandardCharsets.UTF_8);
        Files.writeString(keyDir.resolve("README.txt"), "ignored non-key file", StandardCharsets.UTF_8);
        assertThat(store.loadAllKeys(keyDir)).containsOnlyKeys("ok_valid_fmt");
        assertThat(store.loadAllKeys(keyDir).get("ok_valid_fmt").rawPublicKeyBase64Url()).isEqualTo(validKey.rawPublicKeyBase64Url());

        // 0-byte .key file rejected
        Path emptyDir = tempDir.resolve("empty-key");
        store.ensureSafeDirectory(emptyDir);
        Path emptyKey = emptyDir.resolve("ok_zero.ed25519");
        try (var ch = privateStorages.open(emptyKey, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            assertThat(ch.size()).isZero();
        }
        assertThatThrownBy(() -> store.loadAllKeys(emptyDir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("size");

        // 3-line .key file rejected
        Path threeLineDir = tempDir.resolve("three-line-key");
        store.ensureSafeDirectory(threeLineDir);
        Path threeLineKey = threeLineDir.resolve("ok_three.ed25519");
        try (var ch = privateStorages.open(threeLineKey, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, "line1\nline2\nline3\n");
        }
        assertThatThrownBy(() -> store.loadAllKeys(threeLineDir))
            .isInstanceOf(UnsafeStorageException.class);

        // Existing target .ed25519 refuses to overwrite and leaves existing key intact with zero stray temp files
        Path existingDir = tempDir.resolve("existing-target-key");
        var originalKey = store.generateAndSaveKey(existingDir, new OAuthKeyId("ok_dup_1"));
        assertThatThrownBy(() -> store.generateAndSaveKey(existingDir, new OAuthKeyId("ok_dup_1")))
            .isInstanceOf(java.io.UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        try (var list = Files.list(existingDir)) {
            assertThat(list.map(p -> p.getFileName().toString()).toList()).containsExactly("ok_dup_1.ed25519");
        }
        assertThat(store.loadAllKeys(existingDir).get("ok_dup_1").rawPublicKeyBase64Url())
            .isEqualTo(originalKey.rawPublicKeyBase64Url());

        // Post-move verifyOwnerOnly failure removes moved target .ed25519 so zero orphan files remain
        Path postMoveFailDir = tempDir.resolve("post-move-fail-keys");
        FileOAuthSigningKeyStore postMoveFailStore = createPostMoveFailStore(privateStorages);
        assertThatThrownBy(() -> postMoveFailStore.generateAndSaveKey(postMoveFailDir, new OAuthKeyId("ok_post_fail_1")))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("post-move");
        try (var list = Files.list(postMoveFailDir)) {
            assertThat(list.toList()).isEmpty();
        }

        // PrivateFileVault.isUncOrDevicePath(Path) lexical boundary checks
        assertThat(io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.isUncOrDevicePath(Path.of("\\\\server\\share\\file.env"))).isTrue();
        assertThat(io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.isUncOrDevicePath(tempDir.resolve("CON.txt"))).isTrue();
        assertThat(io.github.jaeseongs95.opermand.store.storage.PrivateFileVault.isUncOrDevicePath(tempDir.resolve("safe-key.ed25519"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0546")
    @Test
    @Tag("fs-links")
    void fileSigningKeyStoreRejectsSymlinkedDirectoriesAndKeyFiles(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        OAuthKeyId keyId = new OAuthKeyId("ok_sym_check_1");

        Path realTargetDir = tempDir.resolve("real-target");
        store.ensureSafeDirectory(realTargetDir);
        store.generateAndSaveKey(realTargetDir, keyId);
        Path validFile = realTargetDir.resolve(keyId.value() + ".ed25519");

        Path symlinkDir = tempDir.resolve("symlink-keys");
        Files.createSymbolicLink(symlinkDir, realTargetDir);
        assertThatThrownBy(() -> store.ensureSafeDirectory(symlinkDir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");
        assertThatThrownBy(() -> store.loadAllKeys(symlinkDir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");
        assertThatThrownBy(() -> store.generateAndSaveKey(symlinkDir, new OAuthKeyId("ok_sym_new")))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");
        assertThatThrownBy(() -> store.deleteKeyFileIfExists(symlinkDir, keyId))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");

        Path linkFileDir = tempDir.resolve("link-file-dir");
        store.ensureSafeDirectory(linkFileDir);
        Files.createSymbolicLink(linkFileDir.resolve("ok_linked.ed25519"), validFile);
        assertThatThrownBy(() -> store.loadAllKeys(linkFileDir))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");
        assertThatThrownBy(() -> store.deleteKeyFileIfExists(linkFileDir, new OAuthKeyId("ok_linked")))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("link");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0547")
    @Test
    @Tag("windows-only")
    void fileSigningKeyStoreRejectsWindowsNtfsJunctionsAcrossAllEntryPoints(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        OAuthKeyId keyId = new OAuthKeyId("ok_junc_check_1");

        Path junctionTarget = tempDir.resolve("junction-target");
        store.ensureSafeDirectory(junctionTarget);
        store.generateAndSaveKey(junctionTarget, keyId);
        Path nestedSub = Files.createDirectory(junctionTarget.resolve("nested"));

        Path junctionDir = TestStorage.createNtfsJunction(tempDir.resolve("oauth-junction-keys"), junctionTarget);
        try {
            assertThat(Files.isDirectory(nestedSub)).isTrue();
            for (Path candidate : List.of(junctionDir, junctionDir.resolve("nested"))) {
                assertThatThrownBy(() -> store.ensureSafeDirectory(candidate))
                    .isInstanceOf(UnsafeStorageException.class);
                assertThatThrownBy(() -> store.loadAllKeys(candidate))
                    .isInstanceOf(UnsafeStorageException.class);
                assertThatThrownBy(() -> store.generateAndSaveKey(candidate, new OAuthKeyId("ok_junc_new")))
                    .isInstanceOf(UnsafeStorageException.class);
                assertThatThrownBy(() -> store.deleteKeyFileIfExists(candidate, keyId))
                    .isInstanceOf(UnsafeStorageException.class);
            }
        } finally {
            Files.deleteIfExists(junctionDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0548")
    @Test
    void fileSigningKeyStoreRefusesDuplicateKeyIdAndDeleteQuietlyHandlesNonEmptyDir(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        Path keyDir = tempDir.resolve("dup-keys");
        store.ensureSafeDirectory(keyDir);
        OAuthKeyId keyId = new OAuthKeyId("ok_dup_key_0001");
        store.generateAndSaveKey(keyDir, keyId);

        assertThatThrownBy(() -> store.generateAndSaveKey(keyDir, keyId))
            .isInstanceOf(java.io.UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        Path nonEmptyDir = Files.createDirectories(tempDir.resolve("non-empty-tmp"));
        Files.writeString(nonEmptyDir.resolve("child"), "keep", StandardCharsets.UTF_8);
        FileOAuthSigningKeyStore.deleteQuietly(nonEmptyDir);
        assertThat(Files.isDirectory(nonEmptyDir)).isTrue();

        // deleteKeyFileIfExists on a non-existent directory is a clean no-op and does not create the directory
        Path absentDir = tempDir.resolve("never-created-keys");
        store.deleteKeyFileIfExists(absentDir, new OAuthKeyId("ok_absent_dir_key"));
        assertThat(Files.exists(absentDir)).isFalse();

        // deleteKeyFileIfExists when target key path is a non-empty directory wraps DirectoryNotEmptyException in UncheckedIOException
        OAuthKeyId blockedKeyId = new OAuthKeyId("ok_dir_blocked_1");
        Path blockedTarget = Files.createDirectories(keyDir.resolve(blockedKeyId.value() + ".ed25519"));
        Files.writeString(blockedTarget.resolve("child"), "keep", StandardCharsets.UTF_8);
        try {
            assertThatThrownBy(() -> store.deleteKeyFileIfExists(keyDir, blockedKeyId))
                .isInstanceOf(java.io.UncheckedIOException.class)
                .hasCauseInstanceOf(IOException.class);
        } finally {
            Files.deleteIfExists(blockedTarget.resolve("child"));
            Files.deleteIfExists(blockedTarget);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0549")
    @Test
    void fileSigningKeyStoreAcceptsCanonicalDirectorySpellingsAndStillRejectsLinks(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);

        Path longKeyDir = tempDir.resolve("oauthlongkeydir");
        store.ensureSafeDirectory(longKeyDir);
        OAuthKeyId keyId = new OAuthKeyId("ok_spelling_1");
        LoadedSigningKey saved = store.generateAndSaveKey(longKeyDir, keyId);

        // Safe unnormalized spelling resolves to the same real directory without false positive rejection
        Path unnormalized = tempDir.resolve("oauthlongkeydir").resolve(".").resolve("..").resolve("oauthlongkeydir");
        store.ensureSafeDirectory(unnormalized);
        assertThat(store.loadAllKeys(unnormalized)).containsKey(keyId.value());
        assertThat(store.loadAllKeys(unnormalized).get(keyId.value()).rawPublicKeyBase64Url())
            .isEqualTo(saved.rawPublicKeyBase64Url());

        // Case-variant directory spelling on case-insensitive volumes must succeed cleanly
        Path caseVariant = tempDir.resolve("OAUTHLONGKEYDIR");
        if (Files.exists(caseVariant, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(longKeyDir, caseVariant)) {
            store.ensureSafeDirectory(caseVariant);
            assertThat(store.loadAllKeys(caseVariant)).containsKey(keyId.value());
        }

        // Windows 8.3 short-path spelling (when enabled on the underlying volume) must succeed cleanly without false positive rejection
        Path shortNameAlias = tempDir.resolve("OAUTHL~1");
        if (Files.exists(shortNameAlias, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(longKeyDir, shortNameAlias)) {
            store.ensureSafeDirectory(shortNameAlias);
            assertThat(store.loadAllKeys(shortNameAlias)).containsKey(keyId.value());
            OAuthKeyId shortKeyId = new OAuthKeyId("ok_short_83_1");
            store.generateAndSaveKey(shortNameAlias, shortKeyId);
            assertThat(store.loadAllKeys(longKeyDir)).containsKey(shortKeyId.value());
            store.deleteKeyFileIfExists(shortNameAlias, shortKeyId);
            assertThat(store.loadAllKeys(longKeyDir)).doesNotContainKey(shortKeyId.value());
        }

        // Actual directory link (symlink or NTFS junction) is still rejected
        Path linkedDir = TestStorage.createDirectoryLink(tempDir.resolve("linked-spelling-keys"), longKeyDir);
        try {
            assertThatThrownBy(() -> store.ensureSafeDirectory(linkedDir))
                .isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> store.loadAllKeys(linkedDir))
                .isInstanceOf(UnsafeStorageException.class);
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    private static FileOAuthSigningKeyStore createFailingVerifyStore(PrivateStorage delegate, AtomicBoolean failOnFileCheck) {
        PrivateStorages failingStorages = new PrivateStorages(List.of(new PrivateStorage() {
            @Override public boolean supports(java.nio.file.FileStore fs) { return delegate.supports(fs); }
            @Override public void createFolder(Path dir) throws IOException { delegate.createFolder(dir); }
            @Override public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
                return delegate.open(file, options);
            }
            @Override public void verifyOwnerOnly(Path file) throws IOException {
                if (failOnFileCheck.get()) {
                    throw new UnsafeStorageException(file.toString(), "simulated permission check failure");
                }
                delegate.verifyOwnerOnly(file);
            }
            @Override public void verifyOwnerOnlyDirectory(Path dir) throws IOException {
                delegate.verifyOwnerOnlyDirectory(dir);
            }
        }));
        return new FileOAuthSigningKeyStore(failingStorages);
    }

    private static FileOAuthSigningKeyStore createPostMoveFailStore(PrivateStorages privateStorages) {
        var postMoveFailingStorages = new PrivateStorages(List.of(new PrivateStorage() {
            @Override public boolean supports(java.nio.file.FileStore fileStore) { return true; }
            @Override public void createFolder(Path dir) throws IOException { privateStorages.createFolder(dir); }
            @Override public FileChannel open(Path file, Set<? extends OpenOption> opts) throws IOException {
                return privateStorages.open(file, opts);
            }
            @Override public void verifyOwnerOnly(Path file) throws IOException {
                if (file.getFileName().toString().endsWith(".ed25519")) {
                    throw new UnsafeStorageException(file.toString(), "simulated post-move ACL verification failure");
                }
                privateStorages.requireOwnerOnlyFile(file);
            }
            @Override public void verifyOwnerOnlyDirectory(Path dir) throws IOException {
                privateStorages.requireOwnerOnlyDirectory(dir);
            }
        }));
        return new FileOAuthSigningKeyStore(postMoveFailingStorages);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1014")
    @Test
    void prunableRefreshTokenAndFamilyQueriesAreMutuallyExclusiveUnionAllWithStableExplain() {
        Instant t0 = Instant.parse("2026-12-10T00:00:00Z");
        Instant cutoff = t0.plusSeconds(3600);
        Instant past = t0.plusSeconds(60);
        Instant future = t0.plusSeconds(7200);
        OAuthClientId client = new OAuthClientId("oc_union_all_client");
        repository.insertClient(new ClientRow(
            client, null, "Union All Client", List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.MANUAL,
            OAuthClientAuthMethod.NONE, t0, "owner", null, null, t0
        ));

        // 1) Revoked-only family (not expired)
        OAuthFamilyId revokedOnlyFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(revokedOnlyFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, past, "owner", OAuthRevocationReason.OWNER_REVOKED));
        String revokedOnlyTok = OAuthTokens.sha256Hex("rt-revoked-only");
        repository.insertRefreshToken(new RefreshTokenRow(revokedOnlyTok, revokedOnlyFam, t0, null));
        // 2) Expired-only family (not revoked)
        OAuthFamilyId expiredOnlyFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(expiredOnlyFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, null, null, null));
        String expiredOnlyTok = OAuthTokens.sha256Hex("rt-expired-only");
        repository.insertRefreshToken(new RefreshTokenRow(expiredOnlyTok, expiredOnlyFam, t0, null));
        // 3) Both revoked AND expired family (must appear exactly ONCE)
        OAuthFamilyId bothFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(bothFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, past, "owner", OAuthRevocationReason.OWNER_REVOKED));
        String bothTok = OAuthTokens.sha256Hex("rt-both");
        repository.insertRefreshToken(new RefreshTokenRow(bothTok, bothFam, t0, null));
        // 4a) Rotated token in live family
        OAuthFamilyId liveFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(liveFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, null, null, null));
        String rotatedLiveTok = OAuthTokens.sha256Hex("rt-rotated-live");
        String activeLiveTok = OAuthTokens.sha256Hex("rt-active-live");
        repository.insertRefreshToken(new RefreshTokenRow(rotatedLiveTok, liveFam, t0, past));
        repository.insertRefreshToken(new RefreshTokenRow(activeLiveTok, liveFam, t0, null));
        // 4b) Rotated token in recently-revoked (not yet prunable) family
        OAuthFamilyId recentRevFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(recentRevFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, future, "owner", OAuthRevocationReason.OWNER_REVOKED));
        String rotatedRecentRevTok = OAuthTokens.sha256Hex("rt-rotated-recent-rev");
        String activeRecentRevTok = OAuthTokens.sha256Hex("rt-active-recent-rev");
        repository.insertRefreshToken(new RefreshTokenRow(rotatedRecentRevTok, recentRevFam, t0, past));
        repository.insertRefreshToken(new RefreshTokenRow(activeRecentRevTok, recentRevFam, t0, null));

        // 4c) Expired AND recently revoked (revoked_at > cutoff, expires_at <= cutoff) with both active and rotated tokens
        OAuthFamilyId expRecentRevFam = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(expRecentRevFam, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, future, "owner", OAuthRevocationReason.OWNER_REVOKED));
        String expRecentRevActiveTok = OAuthTokens.sha256Hex("rt-exp-recent-rev-active");
        String expRecentRevRotatedTok = OAuthTokens.sha256Hex("rt-exp-recent-rev-rotated");
        repository.insertRefreshToken(new RefreshTokenRow(expRecentRevActiveTok, expRecentRevFam, t0, null));
        repository.insertRefreshToken(new RefreshTokenRow(expRecentRevRotatedTok, expRecentRevFam, t0, past));

        // Empty families for family-pruning equivalence (full truth table)
        OAuthFamilyId emptyRev = OAuthFamilyId.random();
        OAuthFamilyId emptyExp = OAuthFamilyId.random();
        OAuthFamilyId emptyBoth = OAuthFamilyId.random();
        OAuthFamilyId emptyExpRecentRev = OAuthFamilyId.random();
        OAuthFamilyId emptyLiveRecentRev = OAuthFamilyId.random();
        repository.insertTokenFamily(new TokenFamilyRow(emptyRev, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, past, "owner", OAuthRevocationReason.OWNER_REVOKED));
        repository.insertTokenFamily(new TokenFamilyRow(emptyExp, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, null, null, null));
        repository.insertTokenFamily(new TokenFamilyRow(emptyBoth, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, past, "owner", OAuthRevocationReason.OWNER_REVOKED));
        repository.insertTokenFamily(new TokenFamilyRow(emptyExpRecentRev, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, past, future, "owner", OAuthRevocationReason.OWNER_REVOKED));
        repository.insertTokenFamily(new TokenFamilyRow(emptyLiveRecentRev, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, future, "owner", OAuthRevocationReason.OWNER_REVOKED));

        List<String> prunableTokens = repository.findPrunableRefreshTokenHashes(cutoff, 100);
        assertThat(prunableTokens).containsExactlyInAnyOrder(
            revokedOnlyTok, expiredOnlyTok, bothTok, rotatedLiveTok, rotatedRecentRevTok,
            expRecentRevActiveTok, expRecentRevRotatedTok
        );
        assertThat(prunableTokens).doesNotContain(activeLiveTok, activeRecentRevTok);

        List<String> prunableFams = repository.findPrunableTokenFamilyIds(cutoff, 100);
        assertThat(prunableFams).containsExactlyInAnyOrder(emptyRev.value(), emptyExp.value(), emptyBoth.value(), emptyExpRecentRev.value());
        assertThat(prunableFams).doesNotContain(emptyLiveRecentRev.value());

        // EXPLAIN plan check against exact production SQL at small volume and high-selectivity larger volume (250+ active live rows)
        String explainRtSql = "EXPLAIN " + JdbcOAuthRepository.FIND_PRUNABLE_REFRESH_TOKEN_HASHES_SQL;
        String explainFamSql = "EXPLAIN " + JdbcOAuthRepository.FIND_PRUNABLE_TOKEN_FAMILY_IDS_SQL;
        String smallPlan = String.join("\n", jdbc.queryForList(explainRtSql, Map.of("cutoff", timestamps.write(cutoff)), String.class));
        assertThat(smallPlan)
            .contains("UNION ALL")
            .doesNotContain("DISTINCT")
            .doesNotContain("tableScan")
            .containsIgnoringCase("IX_OAUTH_TFAM_REV_EXP");
        String smallFamPlan = String.join("\n", jdbc.queryForList(explainFamSql, Map.of("cutoff", timestamps.write(cutoff)), String.class));
        assertThat(smallFamPlan)
            .contains("UNION ALL")
            .doesNotContain("DISTINCT")
            .doesNotContain("tableScan")
            .containsIgnoringCase("IX_OAUTH_TFAM_REV_EXP");

        for (int i = 0; i < 250; i++) {
            OAuthFamilyId f = OAuthFamilyId.random();
            repository.insertTokenFamily(new TokenFamilyRow(f, client, "oauth:u", "https://mcp.example/mcp", "mcp:tools", "owner", t0, null, future, null, null, null));
            repository.insertRefreshToken(new RefreshTokenRow(OAuthTokens.sha256Hex("bulk-live-rt-" + i), f, t0, null));
        }
        String largePlan = String.join("\n", jdbc.queryForList(explainRtSql, Map.of("cutoff", timestamps.write(cutoff)), String.class));
        assertThat(largePlan)
            .contains("UNION ALL")
            .doesNotContain("DISTINCT")
            .doesNotContain("tableScan")
            .containsIgnoringCase("IX_OAUTH_TFAM_REV_EXP");
        String largeFamPlan = String.join("\n", jdbc.queryForList(explainFamSql, Map.of("cutoff", timestamps.write(cutoff)), String.class));
        assertThat(largeFamPlan)
            .contains("UNION ALL")
            .doesNotContain("DISTINCT")
            .doesNotContain("tableScan")
            .containsIgnoringCase("IX_OAUTH_TFAM_REV_EXP");
    }
}
