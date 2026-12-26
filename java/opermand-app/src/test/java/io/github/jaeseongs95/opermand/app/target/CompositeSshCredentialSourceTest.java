package io.github.jaeseongs95.opermand.app.target;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.CredentialPart;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.remote.SshCredentialSource;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class CompositeSshCredentialSourceTest {

    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");
    private static final String PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU";

    private static ConnectionProfile profile(AuthMethod auth, Setting<String> keyRef) {
        return new ConnectionProfile("h.internal", 22, "ops", Setting.given(PIN), Setting.unset(), auth, keyRef,
            Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
    }

    private static final class InMemorySecretStore implements TargetSecretStore {
        private final Map<String, SecretValue> map = new HashMap<>();
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
            String id = String.format("%048x", seq.incrementAndGet());
            map.put(id + ":" + alias.value() + ":" + kind.name(), secret);
            return id;
        }

        @Override
        public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
            SecretValue val = map.get(secretId + ":" + alias.value() + ":" + kind.name());
            return val != null ? new SecretResolution.Found(val) : new SecretResolution.Missing();
        }

        @Override
        public void deleteIfExists(String secretId) {
            map.keySet().removeIf(k -> k.startsWith(secretId + ":"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0486")
    @Test
    @DisplayName("resolves stored password, private key + passphrase, combined keyRef + passphrase, and AGENT modes; fails closed when blob missing")
    void resolvesAndFailsClosed() {
        InMemorySecretStore secrets = new InMemorySecretStore();
        ProfileAlias alias = new ProfileAlias("alpha_rw");
        String pwId = secrets.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("pw-1"));
        String keyId = secrets.store(alias, TargetSecretKind.PRIVATE_KEY, SecretValue.of("pem-body"));
        String phraseId = secrets.store(alias, TargetSecretKind.PASSPHRASE, SecretValue.of("phrase-1"));

        ManagedProfileRecord pwRec = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.PASSWORD, Setting.unset()), false, Setting.unset(), null, pwId, null, NOW);
        LiveTargetRegistry registry = new LiveTargetRegistry(
            new ManagedTargetSnapshot(1L, NOW, List.of(pwRec), List.of()), new Sha256Digester());

        SshCredentialSource fallback = (_, _) -> new CredentialLookup.Resolved(new SshCredential.PrivateKey(
            SecretValue.of("fallback-pem"), Setting.unset(), Setting.given("cert-pub")));
        CompositeSshCredentialSource source = new CompositeSshCredentialSource(registry, fallback, secrets);

        CredentialLookup pwRes = source.resolve(alias, pwRec.connection());
        assertThat(pwRes).isEqualTo(new CredentialLookup.Resolved(new SshCredential.Password(SecretValue.of("pw-1"))));

        // Missing password fails closed
        secrets.deleteIfExists(pwId);
        CredentialLookup missingPw = source.resolve(alias, pwRec.connection());
        assertThat(missingPw).isInstanceOf(CredentialLookup.Missing.class);
        assertThat(((CredentialLookup.Missing) missingPw).misses().getFirst().part()).isEqualTo(CredentialPart.PASSWORD);
        assertThat(((CredentialLookup.Missing) missingPw).misses().getFirst().place()).doesNotContain("pw-1");

        // Key + passphrase from store
        ManagedProfileRecord keyRec = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.KEY, Setting.unset()), false, Setting.unset(), keyId, null, phraseId, NOW);
        registry.publish(new ManagedTargetSnapshot(2L, NOW, List.of(keyRec), List.of()));
        CredentialLookup keyRes = source.resolve(alias, keyRec.connection());
        assertThat(keyRes).isEqualTo(new CredentialLookup.Resolved(new SshCredential.PrivateKey(
            SecretValue.of("pem-body"), Setting.given(SecretValue.of("phrase-1")), Setting.unset())));

        // keyRef via fallback + stored passphrase substitution
        ManagedProfileRecord refPlusPhrase = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.KEY, Setting.given("~/.ssh/id")), false, Setting.unset(), null, null, phraseId, NOW);
        registry.publish(new ManagedTargetSnapshot(3L, NOW, List.of(refPlusPhrase), List.of()));
        CredentialLookup merged = source.resolve(alias, refPlusPhrase.connection());
        assertThat(merged).isEqualTo(new CredentialLookup.Resolved(new SshCredential.PrivateKey(
            SecretValue.of("fallback-pem"), Setting.given(SecretValue.of("phrase-1")), Setting.given("cert-pub"))));

        // AGENT with both stored key & stored password -> KeyAndPassword
        String pw2 = secrets.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("pw-2"));
        ManagedProfileRecord agentBoth = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.unset()), false, Setting.unset(), keyId, pw2, phraseId, NOW);
        registry.publish(new ManagedTargetSnapshot(4L, NOW, List.of(agentBoth), List.of()));
        CredentialLookup agentRes = source.resolve(alias, agentBoth.connection());
        assertThat(agentRes).isInstanceOf(CredentialLookup.Resolved.class);
        assertThat(((CredentialLookup.Resolved) agentRes).credential()).isInstanceOf(SshCredential.KeyAndPassword.class);

        // KEYCHAIN always delegates to fallback
        ManagedProfileRecord keychainRec = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.KEYCHAIN, Setting.unset()), false, Setting.given("svc/acc"), keyId, pw2, phraseId, NOW);
        registry.publish(new ManagedTargetSnapshot(5L, NOW, List.of(keychainRec), List.of()));
        assertThat(source.resolve(alias, keychainRec.connection())).isEqualTo(fallback.resolve(alias, keychainRec.connection()));

        // Missing passphrase fails closed on KEY and AGENT; missing private key fails closed too
        secrets.deleteIfExists(phraseId);
        assertThat(source.resolve(alias, keyRec.connection()))
            .isEqualTo(new CredentialLookup.Missing(List.of(new io.github.jaeseongs95.opermand.app.remote.CredentialMiss(
                CredentialPart.PASSPHRASE, "stored passphrase for profile alpha_rw"))));
        secrets.deleteIfExists(keyId);
        ManagedProfileRecord keyNoPhraseRec = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.KEY, Setting.unset()), false, Setting.unset(), keyId, null, null, NOW);
        registry.publish(new ManagedTargetSnapshot(6L, NOW, List.of(keyNoPhraseRec), List.of()));
        assertThat(source.resolve(alias, keyNoPhraseRec.connection()))
            .isEqualTo(new CredentialLookup.Missing(List.of(new io.github.jaeseongs95.opermand.app.remote.CredentialMiss(
                CredentialPart.PRIVATE_KEY, "stored private key for profile alpha_rw"))));

        // PASSWORD profile without stored password delegates to fallback; AGENT key-only, password-only, missing, and no-secret fallback
        ManagedProfileRecord pwNoStored = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.PASSWORD, Setting.unset()), false, Setting.unset(), keyId, null, null, NOW);
        registry.publish(new ManagedTargetSnapshot(7L, NOW, List.of(pwNoStored), List.of()));
        assertThat(source.resolve(alias, pwNoStored.connection())).isEqualTo(fallback.resolve(alias, pwNoStored.connection()));

        String freshKey = secrets.store(alias, TargetSecretKind.PRIVATE_KEY, SecretValue.of("pem-2"));
        ManagedProfileRecord agentKeyOnly = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.unset()), false, Setting.unset(), freshKey, null, null, NOW);
        registry.publish(new ManagedTargetSnapshot(8L, NOW, List.of(agentKeyOnly), List.of()));
        assertThat(source.resolve(alias, agentKeyOnly.connection()))
            .isEqualTo(new CredentialLookup.Resolved(new SshCredential.PrivateKey(SecretValue.of("pem-2"), Setting.unset(), Setting.unset())));

        ManagedProfileRecord agentPwOnly = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.unset()), false, Setting.unset(), null, pw2, null, NOW);
        registry.publish(new ManagedTargetSnapshot(9L, NOW, List.of(agentPwOnly), List.of()));
        assertThat(source.resolve(alias, agentPwOnly.connection()))
            .isEqualTo(new CredentialLookup.Resolved(new SshCredential.Password(SecretValue.of("pw-2"))));

        // AGENT with missing stored password fails closed
        secrets.deleteIfExists(pw2);
        assertThat(source.resolve(alias, agentPwOnly.connection())).isInstanceOf(CredentialLookup.Missing.class);

        // AGENT with keyId missing fails closed
        ManagedProfileRecord agentMissingKey = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.unset()), false, Setting.unset(), keyId, null, null, NOW);
        registry.publish(new ManagedTargetSnapshot(10L, NOW, List.of(agentMissingKey), List.of()));
        assertThat(source.resolve(alias, agentMissingKey.connection())).isInstanceOf(CredentialLookup.Missing.class);

        // Null secretStore always delegates to fallback
        CompositeSshCredentialSource withoutVault = new CompositeSshCredentialSource(registry, fallback, null);
        assertThat(withoutVault.resolve(alias, agentKeyOnly.connection())).isEqualTo(fallback.resolve(alias, agentKeyOnly.connection()));

        // AGENT with only stored passphrase substitutes passphrase into fallback PrivateKey
        String phrase2 = secrets.store(alias, TargetSecretKind.PASSPHRASE, SecretValue.of("phrase-2"));
        ManagedProfileRecord agentPhraseOnly = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.given("~/.ssh/id")), false, Setting.unset(), null, null, phrase2, NOW);
        registry.publish(new ManagedTargetSnapshot(11L, NOW, List.of(agentPhraseOnly), List.of()));
        assertThat(source.resolve(alias, agentPhraseOnly.connection()))
            .isEqualTo(new CredentialLookup.Resolved(new SshCredential.PrivateKey(
                SecretValue.of("fallback-pem"), Setting.given(SecretValue.of("phrase-2")), Setting.given("cert-pub"))));

        // KEY & AGENT with stored passphrase when fallback returns Missing -> preserves Missing without double fallback call
        CredentialLookup expectedMissing = new CredentialLookup.Missing(List.of(
            new io.github.jaeseongs95.opermand.app.remote.CredentialMiss(CredentialPart.PRIVATE_KEY, "fallback-empty")));
        AtomicInteger fallbackCalls = new AtomicInteger();
        SshCredentialSource missingFallback = (_, _) -> {
            fallbackCalls.incrementAndGet();
            return expectedMissing;
        };
        CompositeSshCredentialSource missingSource = new CompositeSshCredentialSource(registry, missingFallback, secrets);
        assertThat(missingSource.resolve(alias, agentPhraseOnly.connection())).isEqualTo(expectedMissing);
        assertThat(fallbackCalls.get()).isEqualTo(1);

        ManagedProfileRecord keyPhraseFallbackMissing = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.KEY, Setting.given("~/.ssh/id")), false, Setting.unset(), null, null, phrase2, NOW);
        registry.publish(new ManagedTargetSnapshot(12L, NOW, List.of(keyPhraseFallbackMissing), List.of()));
        assertThat(missingSource.resolve(alias, keyPhraseFallbackMissing.connection())).isEqualTo(expectedMissing);

        // AGENT with stored passphrase (and no stored key) fails closed when passphrase secret is missing,
        // never falling through to stored password or fallback source
        String pw3 = secrets.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("pw-3"));
        secrets.deleteIfExists(phrase2);
        ManagedProfileRecord agentMissingPhraseNoPw = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.given("~/.ssh/id")), false, Setting.unset(), null, null, phrase2, NOW);
        registry.publish(new ManagedTargetSnapshot(13L, NOW, List.of(agentMissingPhraseNoPw), List.of()));
        fallbackCalls.set(0);
        assertThat(missingSource.resolve(alias, agentMissingPhraseNoPw.connection()))
            .isEqualTo(new CredentialLookup.Missing(List.of(new io.github.jaeseongs95.opermand.app.remote.CredentialMiss(
                CredentialPart.PASSPHRASE, "stored passphrase for profile alpha_rw"))));
        assertThat(fallbackCalls.get()).isZero();

        ManagedProfileRecord agentMissingPhraseWithPw = new ManagedProfileRecord(alias, new TargetId("alpha"), TargetOrigin.MANAGED,
            profile(AuthMethod.AGENT, Setting.given("~/.ssh/id")), false, Setting.unset(), null, pw3, phrase2, NOW);
        registry.publish(new ManagedTargetSnapshot(14L, NOW, List.of(agentMissingPhraseWithPw), List.of()));
        assertThat(missingSource.resolve(alias, agentMissingPhraseWithPw.connection()))
            .isEqualTo(new CredentialLookup.Missing(List.of(new io.github.jaeseongs95.opermand.app.remote.CredentialMiss(
                CredentialPart.PASSPHRASE, "stored passphrase for profile alpha_rw"))));
        assertThat(fallbackCalls.get()).isZero();
    }
}
