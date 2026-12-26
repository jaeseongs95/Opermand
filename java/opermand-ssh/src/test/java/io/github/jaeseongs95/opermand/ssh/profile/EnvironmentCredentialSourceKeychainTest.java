package io.github.jaeseongs95.opermand.ssh.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.CredentialMiss;
import io.github.jaeseongs95.opermand.app.remote.CredentialPart;
import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies EV-09 OS keychain credential resolution in {@link EnvironmentCredentialSource} when a
 * {@link KeychainCredentialProvider} is present.
 */
@VeridgerKind("SEC")
class EnvironmentCredentialSourceKeychainTest {

    private static final ValidatorFactory VALIDATOR_FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

    @AfterAll
    static void closeValidatorFactory() {
        VALIDATOR_FACTORY.close();
    }

    @TempDir
    Path tempDir;

    @VeridgerCase("SSH_PORTAL-TC-SEC-0792")
    @Test
    @DisplayName("VR-396: keychainEntry with keyRef uses keychain secret as PEM private key without reading disk")
    void keychainEntryWithKeyRefUsesSecretAsPrivateKey() throws IOException {
        List<String> lookups = new ArrayList<>();
        KeychainCredentialProvider provider = (service, account) -> {
            lookups.add(service + "|" + account);
            return new KeychainLookupResult.Found(SecretValue.of("-----BEGIN OPENSSH PRIVATE KEY-----"));
        };

        CredentialLookup lookup = resolve(
            "aws-local",
            "auth = \"keychain\"\nkeychainEntry = \"svc/acct\"\nkeyRef = \"/nonexistent/path/id_ed25519\"",
            Map.of("SSH_MCP_AWS_LOCAL_PASSPHRASE", "pass123"),
            provider
        );

        assertThat(lookups).containsExactly("svc|acct");
        assertThat(lookup).isInstanceOf(CredentialLookup.Resolved.class);
        SshCredential cred = ((CredentialLookup.Resolved) lookup).credential();
        assertThat(cred).isInstanceOf(SshCredential.PrivateKey.class);
        SshCredential.PrivateKey key = (SshCredential.PrivateKey) cred;
        assertThat(new String(key.pem().reveal())).isEqualTo("-----BEGIN OPENSSH PRIVATE KEY-----");
        assertThat(key.passphrase()).isInstanceOf(Setting.Given.class);
        assertThat(new String(((Setting.Given<SecretValue>) key.passphrase()).value().reveal())).isEqualTo("pass123");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0793")
    @Test
    @DisplayName("VR-397: keychainEntry defaults empty service to 'ssh-mcp' and empty account to profile alias")
    void keychainEntryDefaultsServiceAndAccount() throws IOException {
        List<String> lookups = new ArrayList<>();
        KeychainCredentialProvider provider = (service, account) -> {
            lookups.add(service + "|" + account);
            return new KeychainLookupResult.Found(SecretValue.of("kpw-secret"));
        };

        CredentialLookup slash = resolve("prod-box", "auth = \"keychain\"\nkeychainEntry = \"/\"", Map.of(), provider);
        CredentialLookup acctOnly = resolve("prod-box", "auth = \"keychain\"\nkeychainEntry = \"custom-acct\"", Map.of(), provider);

        assertThat(lookups).containsExactly("ssh-mcp|prod-box", "ssh-mcp|custom-acct");
        assertThat(slash).isInstanceOf(CredentialLookup.Resolved.class);
        SshCredential.Password pw = (SshCredential.Password) ((CredentialLookup.Resolved) slash).credential();
        assertThat(new String(pw.password().reveal())).isEqualTo("kpw-secret");
        assertThat(acctOnly).isInstanceOf(CredentialLookup.Resolved.class);
        SshCredential.Password acctPw = (SshCredential.Password) ((CredentialLookup.Resolved) acctOnly).credential();
        assertThat(new String(acctPw.password().reveal())).isEqualTo("kpw-secret");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0794")
    @Test
    @DisplayName("NotFound from keychain yields CredentialLookup.Missing naming service/account; Unavailable yields Unsupported")
    void notFoundYieldsMissingAndUnavailableYieldsUnsupported() throws IOException {
        KeychainCredentialProvider notFound = (_, _) -> new KeychainLookupResult.NotFound();
        CredentialLookup miss = resolve("aws-local", "auth = \"keychain\"\nkeychainEntry = \"svc/acct\"", Map.of(), notFound);
        assertThat(miss).isInstanceOf(CredentialLookup.Missing.class);
        assertThat(((CredentialLookup.Missing) miss).misses())
            .containsExactly(new CredentialMiss(CredentialPart.PASSWORD, "OS keychain entry svc/acct"));

        KeychainCredentialProvider unavail = (_, _) -> new KeychainLookupResult.Unavailable("dbus unset");
        CredentialLookup unsup = resolve("aws-local", "auth = \"keychain\"\nkeychainEntry = \"svc/acct\"", Map.of(), unavail);
        assertThat(unsup).isEqualTo(new CredentialLookup.Unsupported(AuthMethod.KEYCHAIN));
    }

    private final java.util.concurrent.atomic.AtomicInteger fileCounter = new java.util.concurrent.atomic.AtomicInteger();

    private CredentialLookup resolve(String alias, String extraBody, Map<String, String> envMap, KeychainCredentialProvider provider)
            throws IOException {
        Path config = Files.writeString(tempDir.resolve(alias + "-" + fileCounter.incrementAndGet() + ".toml"),
            "[[profiles]]\nname = \"" + alias + "\"\nhost = \"127.0.0.1\"\nuser = \"op\"\n"
                + "trustedHostKey = \"SHA256:test\"\n" + extraBody + "\n");
        ProfileCatalog catalog = new TomlProfileLoader(VALIDATOR).load(config);
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", new HashMap<>(envMap)));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        EnvironmentCredentialSource source = new EnvironmentCredentialSource(env, catalog, storages, provider);
        ProfileAlias profileAlias = new ProfileAlias(alias);
        return source.resolve(profileAlias, catalog.find(profileAlias).orElseThrow().connection());
    }
}
