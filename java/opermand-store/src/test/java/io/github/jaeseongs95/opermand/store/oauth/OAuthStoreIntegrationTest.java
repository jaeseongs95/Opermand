package io.github.jaeseongs95.opermand.store.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.sql.DataSource;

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
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;
import tools.jackson.databind.json.JsonMapper;

@StoreTest
class OAuthStoreIntegrationTest {

    private final JdbcOAuthRepository repository;

    OAuthStoreIntegrationTest(NamedParameterJdbcTemplate jdbc, DataSource dataSource, UtcTimestamps timestamps) {
        this.repository = new JdbcOAuthRepository(jdbc, new SqlBuilder(dataSource), timestamps, JsonMapper.builder().build());
    }

    @Test
    void fileSigningKeyStorePersistsLoadsDeletesAndRejectsSymlinks(@TempDir Path tempDir) throws Exception {
        PrivateStorages privateStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        FileOAuthSigningKeyStore store = new FileOAuthSigningKeyStore(privateStorages);
        Path keyDir = tempDir.resolve("oauth-keys");
        OAuthKeyId keyId = new OAuthKeyId("ok_store_test_1");

        LoadedSigningKey generated = store.generateAndSaveKey(keyDir, keyId);
        assertThat(generated.keyId()).isEqualTo(keyId);
        assertThat(generated.rawPublicKeyBase64Url()).isNotBlank();

        Map<String, LoadedSigningKey> loaded = store.loadAllKeys(keyDir);
        assertThat(loaded).containsKey(keyId.value());
        assertThat(loaded.get(keyId.value()).rawPublicKeyBase64Url()).isEqualTo(generated.rawPublicKeyBase64Url());

        // Symlinked key file (or NTFS junction on unprivileged Windows) must be refused on load
        Path targetFile = Files.writeString(tempDir.resolve("outside.ed25519"), "dummy");
        Path linkFile = keyDir.resolve("ok_symlink_key.ed25519");
        boolean fileSymlinkCreated = false;
        try {
            Files.createSymbolicLink(linkFile, targetFile);
            fileSymlinkCreated = true;
        } catch (java.nio.file.FileSystemException | UnsupportedOperationException ignoredOnUnprivilegedWindows) {
            // Unprivileged Windows without Developer Mode blocks file symlinks; verify NTFS junction rejection below instead.
        }
        if (fileSymlinkCreated) {
            try {
                assertThatThrownBy(() -> store.loadAllKeys(keyDir))
                    .isInstanceOf(UnsafeStorageException.class);
            } finally {
                Files.deleteIfExists(linkFile);
            }
        } else {
            Path junctionTarget = Files.createDirectory(tempDir.resolve("junction-target"));
            Path junctionDir = tempDir.resolve("oauth-junction-keys");
            Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junctionDir.toString(), junctionTarget.toString())
                .redirectErrorStream(true)
                .start();
            String mklinkOut = new String(mklink.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(mklink.waitFor()).as("mklink /J output: %s", mklinkOut).isZero();
            try {
                assertThatThrownBy(() -> store.loadAllKeys(junctionDir))
                    .isInstanceOf(UnsafeStorageException.class);
            } finally {
                Files.deleteIfExists(junctionDir);
            }
        }

        // Corrupted key file formats (missing newline, 3 lines, empty line) must be refused across POSIX and Windows ACL stores
        Path badKey = keyDir.resolve("ok_bad_fmt.ed25519");
        for (String badContent : List.of("singlelineonly", "line1\nline2\nline3", "   \nline2", "line1\n   ")) {
            Files.deleteIfExists(badKey);
            try (var ch = privateStorages.open(badKey, java.util.Set.of(java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))) {
                ch.write(java.nio.ByteBuffer.wrap(badContent.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
            assertThatThrownBy(() -> store.loadAllKeys(keyDir)).isInstanceOf(UnsafeStorageException.class);
        }
        Files.deleteIfExists(badKey);

        // Delete existing key file cleanly
        store.deleteKeyFileIfExists(keyDir, keyId);
        assertThat(Files.exists(keyDir.resolve(keyId.value() + ".ed25519"))).isFalse();
        assertThat(store.loadAllKeys(keyDir)).isEmpty();
    }

    @Test
    void jdbcOAuthRepositorySupportsFullLifecycleAndPruning() {
        Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
        Instant t1 = t0.plusSeconds(60);
        Instant t2 = t0.plusSeconds(3600);

        // 1. Clients
        OAuthClientId manualId = new OAuthClientId("oc_manual_repo_1");
        OAuthClientId dcrId = new OAuthClientId("oc_dcr_repo_1");
        repository.insertClient(new ClientRow(
            manualId, OAuthTokens.sha256Hex("secret-1"), "Manual One",
            List.of("https://client.example/cb"), OAuthRegistrationKind.MANUAL,
            OAuthClientAuthMethod.CLIENT_SECRET_POST, t0, "owner", null, null
        ));
        repository.insertClient(new ClientRow(
            dcrId, null, "DCR One",
            List.of("http://127.0.0.1/cb"), OAuthRegistrationKind.DCR,
            OAuthClientAuthMethod.NONE, t0, "dcr", null, null
        ));

        assertThat(repository.findClient(manualId)).isPresent();
        assertThat(repository.listClients()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(repository.countActiveDcrClients()).isEqualTo(1);
        assertThat(repository.updateManualClient(manualId, "Manual Updated", List.of("https://client.example/cb2"))).isEqualTo(1);
        assertThat(repository.updateManualClient(dcrId, "Cannot Edit DCR", List.of("http://127.0.0.1/cb"))).isZero();

        // 2. Auth code handoff -> issue code -> consume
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
        assertThat(repository.existsUnconsumedHandoff(handoffHash, t0)).isTrue();
        assertThat(repository.findAuthCodeByHandoffHash(handoffHash)).isPresent();

        assertThat(repository.consumeHandoffAndIssueCode(handoffHash, t0, codeHash, "oauth:u1", "owner", t1)).isEqualTo(1);
        assertThat(repository.consumeHandoffAndIssueCode(handoffHash, t0, codeHash, "oauth:u1", "owner", t1)).isZero();
        assertThat(repository.findAuthCodeByCodeHash(codeHash)).isPresent();

        OAuthFamilyId famId = OAuthFamilyId.random();
        assertThat(repository.consumeAuthCode(codeId, t0, famId)).isEqualTo(1);
        assertThat(repository.consumeAuthCode(codeId, t0, famId)).isZero();

        // 3. Token family + refresh token rotation + revocation
        repository.insertTokenFamily(new TokenFamilyRow(
            famId, manualId, "oauth:u1", "https://mcp.example/mcp",
            "mcp:tools offline_access", "owner", t0, null, t2, null, null, null
        ));
        assertThat(repository.isTokenFamilyActive(famId, t0)).isTrue();
        assertThat(repository.listActiveTokenFamilies(t0)).extracting(TokenFamilyRow::familyId).contains(famId);

        String rt1Hash = OAuthTokens.sha256Hex("ort_1");
        repository.insertRefreshToken(new RefreshTokenRow(rt1Hash, famId, t0, null));
        assertThat(repository.rotateRefreshTokenIfActive(rt1Hash, t1)).isEqualTo(1);
        assertThat(repository.rotateRefreshTokenIfActive(rt1Hash, t1)).isZero();
        assertThat(repository.findRefreshToken(rt1Hash)).get().extracting(RefreshTokenRow::rotatedAt).isEqualTo(t1);
        repository.updateTokenFamilyRefreshed(famId, t1, t2.plusSeconds(3600));

        assertThat(repository.revokeTokenFamily(famId, t1, "owner", OAuthRevocationReason.OWNER_REVOKED)).isEqualTo(1);
        assertThat(repository.isTokenFamilyActive(famId, t1)).isFalse();

        // Revoke client cascades
        assertThat(repository.revokeClient(manualId, t1, "owner")).isEqualTo(1);
        assertThat(repository.revokeTokenFamiliesByClient(manualId, t1, "owner", OAuthRevocationReason.CLIENT_REVOKED)).isZero();

        // 4. Signing keys + prune
        OAuthKeyId k1 = new OAuthKeyId("ok_k1");
        OAuthKeyId k2 = new OAuthKeyId("ok_k2");
        repository.insertSigningKey(new SigningKeyRow(k1, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", OAuthKeyState.ACTIVE, t0, null, null));
        assertThat(repository.listSigningKeys()).hasSize(1);
        assertThat(repository.findSigningKey(k1)).isPresent();
        assertThat(repository.markSigningKeyVerifyOnly(k1, t0)).isEqualTo(1);
        repository.insertSigningKey(new SigningKeyRow(k2, "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB", OAuthKeyState.ACTIVE, t0, null, null));
        assertThat(repository.findVerifyOnlyKeysReadyToRetire(t1, 10)).contains(k1);
        assertThat(repository.markSigningKeyRetired(k1, t1)).isEqualTo(1);

        // Prune expired rows (refresh tokens -> families -> auth codes)
        Instant cutoff = t2.plusSeconds(7200);
        List<String> rtHashes = repository.findPrunableRefreshTokenHashes(cutoff, 50);
        assertThat(rtHashes).contains(rt1Hash);
        assertThat(repository.deleteRefreshTokensByHashes(rtHashes)).isGreaterThanOrEqualTo(1);
        List<String> famIds = repository.findPrunableTokenFamilyIds(cutoff, 50);
        assertThat(famIds).contains(famId.value());
        assertThat(repository.deleteTokenFamiliesByIds(famIds)).isGreaterThanOrEqualTo(1);
        List<String> codeIds = repository.findPrunableAuthCodeIds(cutoff, 50);
        assertThat(codeIds).contains(codeId.value());
        assertThat(repository.deleteAuthCodesByIds(codeIds)).isGreaterThanOrEqualTo(1);
    }
}
