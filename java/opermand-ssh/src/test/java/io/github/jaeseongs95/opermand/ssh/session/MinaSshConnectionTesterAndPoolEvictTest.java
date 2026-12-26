package io.github.jaeseongs95.opermand.ssh.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.app.remote.ProfileMetadataSource;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshConnectionTester;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy;
import io.github.jaeseongs95.opermand.ssh.profile.EnvironmentCredentialSource;
import io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileCatalog;
import io.github.jaeseongs95.opermand.ssh.profile.TomlProfileLoader;
import io.github.jaeseongs95.opermand.ssh.testkit.AdapterFixture;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.ssh.testkit.ScriptedCommand;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
@Timeout(120)
class MinaSshConnectionTesterAndPoolEvictTest {

    private static final String USER = "tester";
    private static final String PASSWORD = "secret";

    private EmbeddedSshServer server;
    private AdapterFixture adapter;

    @AfterEach
    void cleanup() throws IOException {
        if (adapter != null) {
            adapter.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0856")
    @Test
    @DisplayName("MinaSshConnectionTester reports Reachable on valid handshake, closes session cleanly, and reports sanitized errors on failures")
    void testsConnectivityAndEvictsPoolSlots(@TempDir Path tempDir) throws IOException {
        server = EmbeddedSshServer.builder()
            .password(USER, PASSWORD)
            .script("echo ok", ScriptedCommand.exits(0, "ok\n", ""))
            .start();

        SshSettings settings = new SshSettings(
            Duration.ofSeconds(5), Duration.ofSeconds(5), 2, Duration.ofSeconds(30), Duration.ofSeconds(5),
            4, 3, HostKeyMode.STRICT, tempDir.resolve("unused-known-hosts")
        );
        adapter = AdapterFixture.start(settings);
        ProfileAlias alias = new ProfileAlias("probe_rw");
        adapter.profiles().put(alias.value(), AdapterFixture.profileWithPin(server, USER, server.hostKeyFingerprint()));
        adapter.credentials().password(alias.value(), PASSWORD);

        SessionConnector connector = new SessionConnector(
            new ProxyJumpResolver(adapter.profiles(), adapter.credentials()),
            new MinaClientFactory(settings, new SshAlgorithmPolicy()),
            new ServerKeyPolicy(settings, new PrivateFiles(List.of(new PosixPrivateStorage(), new AclPrivateStorage()))),
            settings
        );
        MinaSshConnectionTester tester = new MinaSshConnectionTester(connector);
        assertThat(tester.test(alias)).isInstanceOf(SshConnectionTester.ConnectionTestResult.Reachable.class);
        assertThat(tester.test(new ProfileAlias("unknown_prof")))
            .isEqualTo(new SshConnectionTester.ConnectionTestResult.Unreachable(
                ConnectFailureCause.PROFILE_NOT_CONFIGURED.name(),
                ConnectFailureCause.PROFILE_NOT_CONFIGURED.ownerText()
            ));

        // Unexpected runtime exception in connector sanitizes to UNREACHABLE
        SessionConnector brokenConnector = new SessionConnector(
            new ProxyJumpResolver(ignoredAlias -> { throw new IllegalStateException("boom"); }, adapter.credentials()),
            new MinaClientFactory(settings, new SshAlgorithmPolicy()),
            new ServerKeyPolicy(settings, new PrivateFiles(List.of(new PosixPrivateStorage(), new AclPrivateStorage()))),
            settings
        );
        assertThat(new MinaSshConnectionTester(brokenConnector).test(alias))
            .isEqualTo(new SshConnectionTester.ConnectionTestResult.Unreachable(
                ConnectFailureCause.UNREACHABLE.name(),
                ConnectFailureCause.UNREACHABLE.ownerText()
            ));

        // Acquire pooled session, then evict -> re-acquiring creates a fresh session cleanly
        AcquireResult first = adapter.pool().acquire(alias, new CancelSource());
        assertThat(first).isInstanceOf(AcquireResult.Leased.class);
        ((AcquireResult.Leased) first).lease().close();
        adapter.pool().evict(alias);
        adapter.credentials().password(alias.value(), "wrong-password");

        AcquireResult second = adapter.pool().acquire(alias, new CancelSource());
        assertThat(second).isInstanceOf(AcquireResult.Failed.class);
        assertThat(((AcquireResult.Failed) second).failure().cause()).isEqualTo(ConnectFailureCause.AUTHENTICATION_FAILED);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0857")
    @Test
    @DisplayName("EnvironmentCredentialSource honors dynamic ProfileMetadataSource for cert and keychainEntry")
    void usesDynamicMetadataSource(@TempDir Path dir) throws IOException {
        Path cfg = Files.writeString(dir.resolve("profiles.toml"), """
            [[profiles]]
            name = "seed"
            host = "127.0.0.1"
            user = "ops"
            auth = "password"
            """, StandardCharsets.UTF_8);
        ProfileCatalog catalog;
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            catalog = new TomlProfileLoader(factory.getValidator()).load(cfg);
        }

        ProfileAlias dyn = new ProfileAlias("dyn_rw");
        ProfileMetadataSource metadata = alias -> alias.equals(dyn)
            ? new ProfileMetadataSource.ProfileMetadataLookup.Found(true, Setting.given("custom-svc/dyn-acc"))
            : new ProfileMetadataSource.ProfileMetadataLookup.Absent();

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("t", Map.of()));
        EnvironmentCredentialSource source = new EnvironmentCredentialSource(
            env,
            catalog,
            new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage())),
            (service, account) -> "custom-svc".equals(service) && "dyn-acc".equals(account)
                ? new KeychainLookupResult.Found(SecretValue.of("kc-secret"))
                : new KeychainLookupResult.NotFound(),
            metadata
        );

        ConnectionProfile profile = new ConnectionProfile(
            "10.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEYCHAIN, Setting.unset(), Setting.unset(),
            AccessMode.READ_WRITE, TtyMode.NO_TTY
        );
        CredentialLookup resolved = source.resolve(dyn, profile);
        assertThat(resolved).isEqualTo(new CredentialLookup.Resolved(new SshCredential.Password(SecretValue.of("kc-secret"))));
    }
}
