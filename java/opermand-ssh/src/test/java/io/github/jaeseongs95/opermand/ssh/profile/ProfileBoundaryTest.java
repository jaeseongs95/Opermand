package io.github.jaeseongs95.opermand.ssh.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.CredentialPart;
import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import jakarta.validation.Validation;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class ProfileBoundaryTest {

    @TempDir
    Path tempDir;

    private static StandardEnvironment env(Map<String, String> values) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("test", new HashMap<>(values)));
        return environment;
    }

    private static PrivateStorages permissiveStorages() {
        return new PrivateStorages(List.of(new PrivateStorage() {
            @Override public boolean supports(FileStore store) { return true; }
            @Override public void createFolder(Path folder) {}
            @Override public FileChannel open(Path file, Set<? extends OpenOption> options) { throw new UnsupportedOperationException(); }
            @Override public void verifyOwnerOnly(Path file) {}
        }));
    }

    private static PrivateStorages ioFailingStorages() {
        return new PrivateStorages(List.of(new PrivateStorage() {
            @Override public boolean supports(FileStore store) { return true; }
            @Override public void createFolder(Path folder) {}
            @Override public FileChannel open(Path file, Set<? extends OpenOption> options) { throw new UnsupportedOperationException(); }
            @Override public void verifyOwnerOnly(Path file) throws IOException {
                throw new IOException("stat failed");
            }
        }));
    }

    private static PrivateStorages unsafeStorages() {
        return new PrivateStorages(List.of(new PrivateStorage() {
            @Override public boolean supports(FileStore store) { return true; }
            @Override public void createFolder(Path folder) {}
            @Override public FileChannel open(Path file, Set<? extends OpenOption> options) { throw new UnsupportedOperationException(); }
            @Override public void verifyOwnerOnly(Path file) {
                throw new UnsafeStorageException("unsafe", "world readable");
            }
        }));
    }

    private static ConnectionProfile profile(AuthMethod auth, Setting<String> keyRef) {
        return new ConnectionProfile("example.com", 22, "ops", Setting.unset(), Setting.unset(), auth, keyRef, Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
    }

    private static ProfileCatalog catalogWith(ProfileAlias alias, ConnectionProfile profile, boolean cert, Setting<String> keychainEntry) {
        ProfileOptions options = new ProfileOptions(
            Setting.unset(), "operator", true, cert, keychainEntry,
            Duration.ofSeconds(30), 32768, 1024 * 1024, ProfileApproval.AUTO,
            4, Duration.ofMinutes(15), Duration.ofMinutes(30), 0, 64 * 1024 * 1024, Duration.ofMinutes(5));
        return new ProfileCatalog(TomlDefaults.none().normalized(), List.of(new ProfileEntry(alias, profile, options)));
    }

    @Test
    @DisplayName("EnvironmentCredentialSource covers 3-arg ctor, IO/encoding unreadable files, certificate errors, tilde expansion, and keychain entry formats")
    void environmentCredentialSourceBoundaries() throws Exception {
        ProfileAlias alias = new ProfileAlias("app");
        Path keyFile = tempDir.resolve("id_ed25519");
        Files.writeString(keyFile, "PRIVATE-KEY-CONTENT", StandardCharsets.UTF_8);

        // 1. 3-arg constructor + unsafe permissions -> Missing(owner-only)
        ConnectionProfile keyProfile = profile(AuthMethod.KEY, Setting.given(keyFile.toString()));
        ProfileCatalog certCatalog = catalogWith(alias, keyProfile, true, Setting.unset());
        EnvironmentCredentialSource unsafeSrc = new EnvironmentCredentialSource(env(Map.of()), certCatalog, unsafeStorages());
        assertThat(unsafeSrc.resolve(alias, keyProfile)).isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
            assertThat(missing.misses().get(0).place()).contains("owner-only"));

        // 2. PrivateStorages throws IOException -> FileRead.Unreadable -> Missing(cannot be read)
        EnvironmentCredentialSource ioErrSrc = new EnvironmentCredentialSource(env(Map.of()), certCatalog, ioFailingStorages());
        assertThat(ioErrSrc.resolve(alias, keyProfile)).isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
            assertThat(missing.misses().get(0).place()).contains("cannot be read"));

        // 3. Key file with malformed UTF-8 bytes -> Files.readString throws IOException -> Unreadable
        Path badUtf8Key = tempDir.resolve("bad_utf8_key");
        Files.write(badUtf8Key, new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xFD});
        ConnectionProfile badKeyProfile = profile(AuthMethod.KEY, Setting.given(badUtf8Key.toString()));
        EnvironmentCredentialSource okSrc = new EnvironmentCredentialSource(env(Map.of()), certCatalog, permissiveStorages());
        assertThat(okSrc.resolve(alias, badKeyProfile)).isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
            assertThat(missing.misses().get(0).place()).contains("cannot be read"));

        // 4. Certificate edge cases: invalid path (NUL), unreadable UTF-8, directory, empty file
        StandardEnvironment badCertPathEnv = env(Map.of("SSH_MCP_APP_CERT", "bad\0cert"));
        EnvironmentCredentialSource badCertPathSrc = new EnvironmentCredentialSource(badCertPathEnv, certCatalog, permissiveStorages());
        assertThat(badCertPathSrc.resolve(alias, keyProfile)).isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
            assertThat(missing.misses().get(0).part()).isEqualTo(CredentialPart.CERTIFICATE));

        Path badUtf8Cert = tempDir.resolve("bad_cert.pub");
        Files.write(badUtf8Cert, new byte[] {(byte) 0xFF, (byte) 0xFE});
        StandardEnvironment badUtf8CertEnv = env(Map.of("SSH_MCP_APP_CERT", badUtf8Cert.toString()));
        assertThat(new EnvironmentCredentialSource(badUtf8CertEnv, certCatalog, permissiveStorages()).resolve(alias, keyProfile))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
                assertThat(missing.misses().get(0).place()).contains("cannot be read"));

        Path certDir = Files.createDirectory(tempDir.resolve("cert-dir"));
        StandardEnvironment dirCertEnv = env(Map.of("SSH_MCP_APP_CERT", certDir.toString()));
        assertThat(new EnvironmentCredentialSource(dirCertEnv, certCatalog, permissiveStorages()).resolve(alias, keyProfile))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
                assertThat(missing.misses().get(0).place()).contains("not a regular file"));

        Path emptyCert = tempDir.resolve("empty-cert.pub");
        Files.writeString(emptyCert, "", StandardCharsets.UTF_8);
        StandardEnvironment emptyCertEnv = env(Map.of("SSH_MCP_APP_CERT", emptyCert.toString()));
        assertThat(new EnvironmentCredentialSource(emptyCertEnv, certCatalog, permissiveStorages()).resolve(alias, keyProfile))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
                assertThat(missing.misses().get(0).place()).contains("is empty"));

        // 5. Tilde expansion edge cases: bare "~" and leading backslash / non-tilde relative path
        StandardEnvironment homeEnv = env(Map.of("HOME", tempDir.toString()));
        ConnectionProfile tildeOnly = profile(AuthMethod.KEY, Setting.given("~"));
        assertThat(new EnvironmentCredentialSource(homeEnv, catalogWith(alias, tildeOnly, false, Setting.unset()), permissiveStorages()).resolve(alias, tildeOnly))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, missing ->
                assertThat(missing.misses().get(0).place()).contains("not a regular file"));

        ConnectionProfile leadingSlash = profile(AuthMethod.KEY, Setting.given("\\nonexistent-relative-key"));
        assertThat(new EnvironmentCredentialSource(homeEnv, catalogWith(alias, leadingSlash, false, Setting.unset()), permissiveStorages()).resolve(alias, leadingSlash))
            .isInstanceOf(CredentialLookup.Missing.class);

        // 6. Agent with key + password -> KeyAndPassword
        StandardEnvironment agentEnv = env(Map.of(
            "SSH_MCP_APP_KEY", keyFile.toString(),
            "SSH_MCP_APP_PASSWORD", "fallback-pw"));
        ConnectionProfile agentProfile = profile(AuthMethod.AGENT, Setting.unset());
        ProfileCatalog noCertCatalog = catalogWith(alias, agentProfile, false, Setting.unset());
        assertThat(new EnvironmentCredentialSource(agentEnv, noCertCatalog, permissiveStorages()).resolve(alias, agentProfile))
            .isInstanceOfSatisfying(CredentialLookup.Resolved.class, resolved ->
                assertThat(resolved.credential()).isInstanceOf(SshCredential.KeyAndPassword.class));

        // 7. Keychain entry parsing: blank service ("/custom-acct"), blank account ("custom-svc/"), NotFound with keyRef -> PRIVATE_KEY
        ConnectionProfile kcWithKey = profile(AuthMethod.KEYCHAIN, Setting.given("some-key-ref"));
        ProfileCatalog kcCat1 = catalogWith(alias, kcWithKey, false, Setting.given("/custom-acct"));
        KeychainCredentialProvider notFoundKc = (svc, acct) -> new KeychainLookupResult.NotFound();
        assertThat(new EnvironmentCredentialSource(env(Map.of()), kcCat1, permissiveStorages(), notFoundKc).resolve(alias, kcWithKey))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, m -> {
                assertThat(m.misses().get(0).part()).isEqualTo(CredentialPart.PRIVATE_KEY);
                assertThat(m.misses().get(0).place()).contains("ssh-mcp/custom-acct");
            });

        ProfileCatalog kcCat2 = catalogWith(alias, kcWithKey, false, Setting.given("custom-svc/"));
        assertThat(new EnvironmentCredentialSource(env(Map.of()), kcCat2, permissiveStorages(), notFoundKc).resolve(alias, kcWithKey))
            .isInstanceOfSatisfying(CredentialLookup.Missing.class, m ->
                assertThat(m.misses().get(0).place()).contains("custom-svc/app"));
    }

    @Test
    @DisplayName("TomlProfileLoader reports unreadable malformed UTF-8 files cleanly")
    void tomlProfileLoaderUnreadableFile() throws Exception {
        Path badUtf8 = tempDir.resolve("bad.toml");
        Files.write(badUtf8, new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00});
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            TomlProfileLoader loader = new TomlProfileLoader(factory.getValidator(), new RecordingProfileEvents());
            assertThatThrownBy(() -> loader.load(badUtf8))
                .isInstanceOf(ProfileConfigException.class)
                .extracting(e -> ((ProfileConfigException) e).code())
                .isEqualTo(ProfileConfigException.Code.UNREADABLE);
        }
    }
}
