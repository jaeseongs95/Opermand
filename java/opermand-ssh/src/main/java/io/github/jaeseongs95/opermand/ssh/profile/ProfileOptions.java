package io.github.jaeseongs95.opermand.ssh.profile;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * Profile-specific metadata consumed at runtime besides connection coordinates.
 *
 * @param cert whether an OpenSSH certificate goes with the key
 * @param keychainEntry optional OS keychain service/account entry for keychain auth
 */
public record ProfileOptions(boolean cert, Setting<String> keychainEntry) {

    public ProfileOptions {
        Objects.requireNonNull(keychainEntry, "keychainEntry");
    }
}
