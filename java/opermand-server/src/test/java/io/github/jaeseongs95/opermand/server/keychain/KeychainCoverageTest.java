package io.github.jaeseongs95.opermand.server.keychain;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class KeychainCoverageTest {

    @Test
    @DisplayName("LinuxSecretToolKeychain handles default constructor, blank D-Bus, non-zero exit, newline-only stdout, IO and interrupt errors")
    void linuxSecretToolKeychainBoundaries() {
        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");

        // Public constructor
        LinuxSecretToolKeychain defaultInstance = new LinuxSecretToolKeychain(new MockEnvironment());
        assertThat(defaultInstance.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        // Blank D-Bus env
        MockEnvironment blankDbus = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "   ");
        LinuxSecretToolKeychain blankKeychain = new LinuxSecretToolKeychain(blankDbus, true, (cmd, t) -> new LinuxSecretToolKeychain.CommandOutput(0, "ok", false));
        assertThat(blankKeychain.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        // Non-zero exit code other than 1
        LinuxSecretToolKeychain exit2 = new LinuxSecretToolKeychain(env, true, (cmd, t) -> new LinuxSecretToolKeychain.CommandOutput(2, "", false));
        assertThat(exit2.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        // Newline-only stdout (both \r and \n) -> NotFound
        LinuxSecretToolKeychain blankOut = new LinuxSecretToolKeychain(env, true, (cmd, t) -> new LinuxSecretToolKeychain.CommandOutput(0, "\r\n\n", false));
        assertThat(blankOut.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.NotFound.class);

        // IOException from runner
        LinuxSecretToolKeychain ioFail = new LinuxSecretToolKeychain(env, true, (cmd, t) -> {
            throw new IOException("spawn failed");
        });
        assertThat(ioFail.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        // InterruptedException from runner sets interrupt flag and returns Unavailable
        LinuxSecretToolKeychain interrupted = new LinuxSecretToolKeychain(env, true, (cmd, t) -> {
            throw new InterruptedException("interrupted");
        });
        try {
            assertThat(interrupted.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("WindowsCredReadKeychain.decodeCredentialBlob handles even/odd UTF-8 without NULs, 1-byte blobs, and NUL-only blobs")
    void windowsCredReadDecodeBoundaries() {
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("abcd".getBytes(StandardCharsets.UTF_8))).isEqualTo("abcd");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("x".getBytes(StandardCharsets.UTF_8))).isEqualTo("x");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(new byte[] {0, 0})).isEmpty();
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(new byte[0])).isEmpty();
    }

    @Test
    @DisplayName("WindowsCredReadKeychain reports Unavailable when Win32 CredReadW returns a non-NOT_FOUND error")
    void windowsCredReadWin32ParameterError() {
        WindowsCredReadKeychain keychain = WindowsCredReadKeychain.tryCreate();
        if (keychain == null) {
            return;
        }
        assertThat(keychain.lookup("svc-" + "x".repeat(40_000), "acct"))
            .isInstanceOf(KeychainLookupResult.Unavailable.class);
    }
}
