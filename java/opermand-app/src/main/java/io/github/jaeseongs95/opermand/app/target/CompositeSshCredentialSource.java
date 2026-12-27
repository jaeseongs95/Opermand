package io.github.jaeseongs95.opermand.app.target;

import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.CredentialMiss;
import io.github.jaeseongs95.opermand.app.remote.CredentialPart;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.remote.SshCredentialSource;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * Resolves SSH credentials by checking encrypted write-only UI secrets in {@link TargetSecretStore} first
 * for managed profiles and delegating all reference-based credentials ({@code keyRef}, environment variables,
 * certificates, OS keychain) to the fallback {@link SshCredentialSource}.
 */
public final class CompositeSshCredentialSource implements SshCredentialSource {

    private final LiveTargetRegistry registry;
    private final SshCredentialSource fallback;
    private final TargetSecretStore secretStore;

    public CompositeSshCredentialSource(
        LiveTargetRegistry registry,
        SshCredentialSource fallback,
        TargetSecretStore secretStore
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.secretStore = secretStore;
    }

    @Override
    public CredentialLookup resolve(ProfileAlias alias, ConnectionProfile profile) {
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(profile, "profile");
        ManagedProfileRecord record = registry.findManagedProfile(alias);
        if (record == null || secretStore == null || !hasAnyStoredSecret(record)) {
            return fallback.resolve(alias, profile);
        }
        return switch (profile.auth()) {
            case PASSWORD -> resolvePassword(alias, profile, record);
            case KEY -> resolveKey(alias, profile, record);
            case AGENT -> resolveAgent(alias, profile, record);
            case KEYCHAIN -> fallback.resolve(alias, profile);
        };
    }

    private CredentialLookup resolvePassword(ProfileAlias alias, ConnectionProfile profile, ManagedProfileRecord record) {
        if (!record.hasStoredPassword()) {
            return fallback.resolve(alias, profile);
        }
        return switch (secretStore.resolve(record.passwordSecretId(), alias, TargetSecretKind.PASSWORD)) {
            case TargetSecretStore.SecretResolution.Found(SecretValue value) ->
                new CredentialLookup.Resolved(new SshCredential.Password(value));
            case TargetSecretStore.SecretResolution.Missing _ ->
                missing(CredentialPart.PASSWORD, "stored password for profile " + alias.value());
        };
    }

    private CredentialLookup resolveKey(ProfileAlias alias, ConnectionProfile profile, ManagedProfileRecord record) {
        Setting<SecretValue> passphrase = resolveStoredPassphrase(alias, record);
        if (passphrase == null) {
            return missing(CredentialPart.PASSPHRASE, "stored passphrase for profile " + alias.value());
        }
        return resolveKeyWithPassphrase(alias, profile, record, passphrase);
    }

    private Setting<SecretValue> resolveStoredPassphrase(ProfileAlias alias, ManagedProfileRecord record) {
        if (!record.hasStoredPassphrase()) {
            return Setting.unset();
        }
        return switch (secretStore.resolve(record.passphraseSecretId(), alias, TargetSecretKind.PASSPHRASE)) {
            case TargetSecretStore.SecretResolution.Found(SecretValue value) -> Setting.given(value);
            case TargetSecretStore.SecretResolution.Missing _ -> null;
        };
    }

    private CredentialLookup resolveKeyWithPassphrase(
        ProfileAlias alias,
        ConnectionProfile profile,
        ManagedProfileRecord record,
        Setting<SecretValue> passphrase
    ) {
        if (record.hasStoredKey()) {
            return switch (secretStore.resolve(record.keySecretId(), alias, TargetSecretKind.PRIVATE_KEY)) {
                case TargetSecretStore.SecretResolution.Found(SecretValue value) ->
                    new CredentialLookup.Resolved(new SshCredential.PrivateKey(value, passphrase, Setting.unset()));
                case TargetSecretStore.SecretResolution.Missing _ ->
                    missing(CredentialPart.PRIVATE_KEY, "stored private key for profile " + alias.value());
            };
        }
        CredentialLookup delegated = fallback.resolve(alias, profile);
        if (passphrase instanceof Setting.Given<SecretValue>
            && delegated instanceof CredentialLookup.Resolved(
                SshCredential.PrivateKey(SecretValue pem, Setting<SecretValue> existingPassphrase, Setting<String> certificate)
            )
            && !existingPassphrase.isGiven()) {
            return new CredentialLookup.Resolved(new SshCredential.PrivateKey(pem, passphrase, certificate));
        }
        return delegated;
    }

    private CredentialLookup resolveAgent(ProfileAlias alias, ConnectionProfile profile, ManagedProfileRecord record) {
        SshCredential.PrivateKey resolvedKey = null;
        CredentialLookup delegatedKeyLookup = null;
        if (record.hasStoredKey() || record.hasStoredPassphrase()) {
            Setting<SecretValue> passphrase = resolveStoredPassphrase(alias, record);
            if (passphrase == null) {
                return missing(CredentialPart.PASSPHRASE, "stored passphrase for profile " + alias.value());
            }
            ConnectionProfile keyProfile = new ConnectionProfile(
                profile.host(),
                profile.port(),
                profile.user(),
                profile.pinnedHostKey(),
                profile.via(),
                AuthMethod.KEY,
                profile.keyRef(),
                profile.workdir(),
                profile.access(),
                profile.tty()
            );
            CredentialLookup keyLookup = resolveKeyWithPassphrase(alias, keyProfile, record, passphrase);
            if (record.hasStoredKey()) {
                if (!(keyLookup instanceof CredentialLookup.Resolved(SshCredential.PrivateKey pk))) {
                    return keyLookup;
                }
                resolvedKey = pk;
            } else if (keyLookup instanceof CredentialLookup.Resolved(SshCredential.PrivateKey pk)) {
                resolvedKey = pk;
            } else {
                delegatedKeyLookup = keyLookup;
            }
        }
        SshCredential.Password resolvedPassword = null;
        if (record.hasStoredPassword()) {
            CredentialLookup pwLookup = resolvePassword(alias, profile, record);
            if (!(pwLookup instanceof CredentialLookup.Resolved(SshCredential.Password pw))) {
                return pwLookup;
            }
            resolvedPassword = pw;
        }
        if (resolvedKey != null && resolvedPassword != null) {
            return new CredentialLookup.Resolved(new SshCredential.KeyAndPassword(resolvedKey, resolvedPassword));
        }
        if (resolvedKey != null) {
            return new CredentialLookup.Resolved(resolvedKey);
        }
        if (resolvedPassword != null) {
            return new CredentialLookup.Resolved(resolvedPassword);
        }
        return delegatedKeyLookup != null ? delegatedKeyLookup : fallback.resolve(alias, profile);
    }

    private static boolean hasAnyStoredSecret(ManagedProfileRecord record) {
        return record.hasStoredKey() || record.hasStoredPassword() || record.hasStoredPassphrase();
    }

    private static CredentialLookup.Missing missing(CredentialPart part, String place) {
        return new CredentialLookup.Missing(List.of(new CredentialMiss(part, place)));
    }
}
