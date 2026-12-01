package io.github.jaeseongs95.opermand.server.keychain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;

/** Unit tests for {@link LinuxSecretToolKeychain}. */
class LinuxSecretToolKeychainTest {

    @Test
    @DisplayName("Requires POSIX support and DBUS_SESSION_BUS_ADDRESS before invoking secret-tool")
    void unavailableWithoutPosixOrDbus() {
        MockEnvironment env = new MockEnvironment();
        LinuxSecretToolKeychain nonPosix = new LinuxSecretToolKeychain(env, false, (cmd, t) -> {
            throw new AssertionError("should not run");
        });
        assertThat(nonPosix.lookup("ssh-mcp", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        LinuxSecretToolKeychain noDbus = new LinuxSecretToolKeychain(env, true, (cmd, t) -> {
            throw new AssertionError("should not run");
        });
        KeychainLookupResult res = noDbus.lookup("ssh-mcp", "acct");
        assertThat(res).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(((KeychainLookupResult.Unavailable) res).reason()).contains("DBUS_SESSION_BUS_ADDRESS");
    }

    @Test
    @DisplayName("Maps secret-tool exit 0/1/timeout/IOException cleanly with trailing newline stripped")
    void mapsSecretToolOutcomes() {
        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");
        List<List<String>> recorded = new ArrayList<>();

        LinuxSecretToolKeychain foundKc = new LinuxSecretToolKeychain(env, true, (cmd, timeout) -> {
            recorded.add(cmd);
            return new LinuxSecretToolKeychain.CommandOutput(0, "my-secret-value\n", false);
        });
        KeychainLookupResult found = foundKc.lookup("ssh-mcp", "prod");
        assertThat(recorded).containsExactly(List.of("secret-tool", "lookup", "service", "ssh-mcp", "account", "prod"));
        assertThat(found).isInstanceOf(KeychainLookupResult.Found.class);
        assertThat(new String(((KeychainLookupResult.Found) found).secret().reveal())).isEqualTo("my-secret-value");

        LinuxSecretToolKeychain missingKc = new LinuxSecretToolKeychain(env, true,
            (cmd, t) -> new LinuxSecretToolKeychain.CommandOutput(1, "", false));
        assertThat(missingKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.NotFound.class);

        LinuxSecretToolKeychain timeoutKc = new LinuxSecretToolKeychain(env, true,
            (cmd, t) -> new LinuxSecretToolKeychain.CommandOutput(-1, "", true));
        assertThat(timeoutKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        LinuxSecretToolKeychain ioErrKc = new LinuxSecretToolKeychain(env, true, (cmd, t) -> {
            throw new IOException("No such file");
        });
        assertThat(ioErrKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);
    }
}
