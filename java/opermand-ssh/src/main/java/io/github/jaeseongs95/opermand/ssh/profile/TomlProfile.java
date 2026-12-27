package io.github.jaeseongs95.opermand.ssh.profile;

import java.util.Objects;
import java.util.stream.Stream;

import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * One {@code [[profiles]]} table as it is written. {@code name}, {@code host} and {@code user} are required; every other active key is
 * optional. Unknown keys are rejected strictly by the TOML mapper.
 */
record TomlProfile(
    @NotNull(message = "is required") @Size(min = 1, message = "must not be empty") String name,
    @NotNull(message = "is required") @Size(min = 1, message = "must not be empty") String host,
    @Min(1) @Max(65535) Long port,
    @NotNull(message = "is required") @Size(min = 1, message = "must not be empty") String user,
    @Pattern(regexp = "agent|key|password|keychain", message = "must be one of agent, key, password, keychain") String auth,
    String keyRef,
    String keychainEntry,
    String via,
    String workdir,
    @Pattern(regexp = "(?s)\\s*\\S.*", message = "trustedHostKey cannot be empty") String trustedHostKey,
    Boolean tty,
    Boolean readOnly,
    Boolean cert,
    String group,
    String role,
    Boolean announceAgent,
    Long timeout,
    Long maxChars,
    Long maxOutputBytes,
    String approvalPolicy,
    Long sessionMaxPerConnection,
    Long sessionIdleTimeoutMs,
    Long sessionBackgroundMaxMs,
    Long commandQuotaPerDay,
    Long transferMaxBytes,
    Long transferTimeoutMs) {

    boolean hasLegacyKeys() {
        return Stream.of(
            group,
            role,
            announceAgent,
            timeout,
            maxChars,
            maxOutputBytes,
            approvalPolicy,
            sessionMaxPerConnection,
            sessionIdleTimeoutMs,
            sessionBackgroundMaxMs,
            commandQuotaPerDay,
            transferMaxBytes,
            transferTimeoutMs
        ).anyMatch(Objects::nonNull);
    }

    /**
     * The entry of this profile: its name, how to connect, and its active profile options.
     *
     * @throws IllegalArgumentException when the name, the jump profile name or the connection is not valid for the domain types
     */
    ProfileEntry entry() {
        return new ProfileEntry(
            new ProfileAlias(name),
            connection(),
            new ProfileOptions(Boolean.TRUE.equals(cert), keychainEntry != null ? Setting.given(keychainEntry) : Setting.unset())
        );
    }

    private ConnectionProfile connection() {
        return new ConnectionProfile(
            host,
            port != null ? Math.toIntExact(port) : 22,
            user,
            trustedHostKey != null ? Setting.given(trustedHostKey.strip()) : Setting.unset(),
            via != null ? Setting.given(new ProfileAlias(via)) : Setting.unset(),
            auth != null ? AuthMethod.fromWire(auth).orElseThrow(() -> new IllegalArgumentException("Unknown auth method: " + auth)) : AuthMethod.AGENT,
            keyRef != null ? Setting.given(keyRef) : Setting.unset(),
            workdir != null ? Setting.given(workdir) : Setting.unset(),
            Boolean.TRUE.equals(readOnly) ? AccessMode.READ_ONLY : AccessMode.READ_WRITE,
            Boolean.TRUE.equals(tty) ? TtyMode.TTY : TtyMode.NO_TTY);
    }
}
