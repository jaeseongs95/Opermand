package io.github.jaeseongs95.opermand.server.keychain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Unit tests for {@link LinuxSecretToolKeychain}. */
@VeridgerKind("SEC")
class LinuxSecretToolKeychainTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0945")
    @Test
    @DisplayName("Requires POSIX support and DBUS_SESSION_BUS_ADDRESS before invoking secret-tool")
    void unavailableWithoutPosixOrDbus() {
        MockEnvironment env = new MockEnvironment();
        LinuxSecretToolKeychain nonPosix = new LinuxSecretToolKeychain(env, false, (_, _) -> {
            throw new AssertionError("should not run");
        });
        assertThat(nonPosix.lookup("ssh-mcp", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        LinuxSecretToolKeychain noDbus = new LinuxSecretToolKeychain(env, true, (_, _) -> {
            throw new AssertionError("should not run");
        });
        KeychainLookupResult res = noDbus.lookup("ssh-mcp", "acct");
        assertThat(res).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(((KeychainLookupResult.Unavailable) res).reason()).contains("DBUS_SESSION_BUS_ADDRESS");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0946")
    @Test
    @DisplayName("Maps secret-tool exit 0/1/timeout/IOException cleanly with trailing newline stripped")
    void mapsSecretToolOutcomes() {
        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");
        List<List<String>> recorded = new ArrayList<>();

        LinuxSecretToolKeychain foundKc = new LinuxSecretToolKeychain(env, true, (cmd, _) -> {
            recorded.add(cmd);
            return new LinuxSecretToolKeychain.CommandOutput(0, "my-secret-value\n", false);
        });
        KeychainLookupResult found = foundKc.lookup("ssh-mcp", "prod");
        assertThat(recorded).containsExactly(List.of("secret-tool", "lookup", "--", "service", "ssh-mcp", "account", "prod"));
        assertThat(found).isInstanceOf(KeychainLookupResult.Found.class);
        assertThat(new String(((KeychainLookupResult.Found) found).secret().reveal())).isEqualTo("my-secret-value");

        // Rejects leading dashes, blank inputs, and control characters without running secret-tool.
        LinuxSecretToolKeychain failOnRun = new LinuxSecretToolKeychain(env, true, (cmd, _) -> {
            throw new AssertionError("option-injection or control attribute should never reach runner: " + cmd);
        });
        assertThat(failOnRun.lookup("--unlock", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(failOnRun.lookup("ssh-mcp", "-h")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(failOnRun.lookup("  ", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(failOnRun.lookup("ssh\nmcp", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        LinuxSecretToolKeychain missingKc = new LinuxSecretToolKeychain(env, true,
            (_, _) -> new LinuxSecretToolKeychain.CommandOutput(1, "", false));
        assertThat(missingKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.NotFound.class);

        LinuxSecretToolKeychain timeoutKc = new LinuxSecretToolKeychain(env, true,
            (_, _) -> new LinuxSecretToolKeychain.CommandOutput(-1, "", true));
        assertThat(timeoutKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);

        LinuxSecretToolKeychain ioErrKc = new LinuxSecretToolKeychain(env, true, (_, _) -> {
            throw new IOException("No such file");
        });
        assertThat(ioErrKc.lookup("ssh-mcp", "prod")).isInstanceOf(KeychainLookupResult.Unavailable.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0947")
    @Test
    @DisplayName("runProcess drains >128 KiB stdout/stderr without deadlock and fails closed with Unavailable on truncation")
    void runProcessDrainsLargeStdoutAndStderrWithoutDeadlock() throws Exception {
        String javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        LinuxSecretToolKeychain.CommandOutput output = LinuxSecretToolKeychain.runProcess(
            List.of(javaBin, "-cp", cp, LoudProcessMain.class.getName()),
            5L
        );
        assertThat(output.timedOut()).isFalse();
        assertThat(output.exitCode()).isZero();
        assertThat(output.truncated()).isTrue();
        assertThat(output.stdout().length()).isEqualTo(128 * 1024);
        assertThat(output.stdout()).startsWith("OK-");

        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");
        LinuxSecretToolKeychain truncatedKc = new LinuxSecretToolKeychain(env, true, (_, _) -> output);
        KeychainLookupResult lookup = truncatedKc.lookup("ssh-mcp", "prod");
        assertThat(lookup).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(((KeychainLookupResult.Unavailable) lookup).reason()).contains("exceeded maximum");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0948")
    @Test
    @DisplayName("runProcess propagates DBUS_SESSION_BUS_ADDRESS into the child process environment")
    void runProcessPropagatesDbusEnvironment() throws Exception {
        String javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        LinuxSecretToolKeychain.CommandOutput output = LinuxSecretToolKeychain.runProcess(
            List.of(javaBin, "-cp", cp, EchoDbusMain.class.getName()),
            5L,
            "unix:path=/tmp/test-dbus-bus"
        );
        assertThat(output.timedOut()).isFalse();
        assertThat(output.exitCode()).isZero();
        assertThat(output.truncated()).isFalse();
        assertThat(output.stdout().trim()).isEqualTo("unix:path=/tmp/test-dbus-bus");

        LinuxSecretToolKeychain.CommandOutput blankDbus = LinuxSecretToolKeychain.runProcess(
            List.of(javaBin, "-cp", cp, EchoDbusMain.class.getName()),
            5L,
            "   "
        );
        assertThat(blankDbus.timedOut()).isFalse();
        assertThat(blankDbus.exitCode()).isZero();
        assertThat(blankDbus.stdout()).doesNotContain("   ");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0949")
    @Test
    @DisplayName("readBoundedOutput flags straddling chunk overflow and preserves non-truncated status on zero-byte reads at exact cap")
    void readBoundedOutputHandlesStraddlingChunkAndZeroReadAtExactCap() throws IOException {
        InputStream straddling = new InputStream() {
            private int calls;

            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte @NonNull [] b, int off, int len) {
                calls++;
                if (calls == 1) {
                    int n = Math.min(10, len);
                    Arrays.fill(b, off, off + n, (byte) 'a');
                    return n;
                }
                if (calls <= 33) {
                    Arrays.fill(b, off, off + len, (byte) 'b');
                    return len;
                }
                return -1;
            }
        };
        LinuxSecretToolKeychain.BoundedOutput overflow = LinuxSecretToolKeychain.readBoundedOutput(straddling);
        assertThat(overflow.truncated()).isTrue();
        assertThat(overflow.text()).hasSize(128 * 1024).startsWith("aaaaaaaaaa");

        InputStream exactCapWithZeroRead = new InputStream() {
            private int calls;

            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte @NonNull [] b, int off, int len) {
                calls++;
                if (calls <= 32) {
                    Arrays.fill(b, off, off + len, (byte) 'c');
                    return len;
                }
                if (calls == 33) {
                    return 0;
                }
                return -1;
            }
        };
        LinuxSecretToolKeychain.BoundedOutput exact = LinuxSecretToolKeychain.readBoundedOutput(exactCapWithZeroRead);
        assertThat(exact.truncated()).isFalse();
        assertThat(exact.text()).hasSize(128 * 1024);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0950")
    @Test
    @DisplayName("Default constructor fails closed when no unlocked session D-Bus secret-tool backend is reachable")
    void defaultConstructorFailsClosedWithoutReachableSecretService() {
        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/nonexistent/opermand-test-bus");
        LinuxSecretToolKeychain keychain = new LinuxSecretToolKeychain(env);
        KeychainLookupResult result = keychain.lookup("opermand-test-service", "opermand-test-account");
        assertThat(result).isNotInstanceOf(KeychainLookupResult.Found.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0951")
    @Test
    @DisplayName("scrubChildEnvironment strips server secrets and loader injection variables while preserving D-Bus and safe locale keys")
    void scrubChildEnvironmentRemovesSecretsAndPreservesSafeKeys() {
        java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("HOME", "/home/opermand");
        env.put("LC_ALL", "C.UTF-8");
        env.put("BRIDGE_ADMIN_TOKEN", "secret-admin");
        env.put("OPERMAND_DEVICE_TOKEN", "secret-dev");
        env.put("LD_PRELOAD", "/tmp/evil.so");
        env.put("JAVA_TOOL_OPTIONS", "-agentlib:jdwp");

        env.put("SYSTEMROOT", "C:\\Windows");
        env.put("TEMP", "/tmp/bad");
        env.put("TMP", "/tmp/bad");
        LinuxSecretToolKeychain.scrubChildEnvironment(env, "unix:path=/run/user/1000/bus");

        assertThat(env).containsOnlyKeys("PATH", "HOME", "LC_ALL", "DBUS_SESSION_BUS_ADDRESS");
        assertThat(env.get("DBUS_SESSION_BUS_ADDRESS")).isEqualTo("unix:path=/run/user/1000/bus");

        AssertionError fatal = new AssertionError("boom");
        java.util.concurrent.CompletableFuture<LinuxSecretToolKeychain.BoundedOutput> failedFuture =
            java.util.concurrent.CompletableFuture.failedFuture(fatal);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LinuxSecretToolKeychain.awaitStdout(failedFuture, 1))
            .isSameAs(fatal);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1025")
    @Test
    @DisplayName("awaitStdout and runProcess cancel incomplete stdoutFuture on InterruptedException and lookup restores interrupt status")
    void interruptsCancelStdoutFutureAndRestoreInterruptFlag() {
        java.util.concurrent.CompletableFuture<LinuxSecretToolKeychain.BoundedOutput> pending = new java.util.concurrent.CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> LinuxSecretToolKeychain.awaitStdout(pending, 5))
                .isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted();
        }
        assertThat(pending.isCancelled()).isTrue();

        java.util.concurrent.CountDownLatch unblockRead = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean destroyed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<LinuxSecretToolKeychain.BoundedOutput>> observedFuture =
            new java.util.concurrent.atomic.AtomicReference<>();
        Process interruptingProcess = new Process() {
            @Override
            public java.io.OutputStream getOutputStream() {
                return java.io.OutputStream.nullOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return new InputStream() {
                    @Override
                    public int read() throws IOException {
                        try {
                            unblockRead.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new java.io.InterruptedIOException("drain interrupted");
                        }
                        return -1;
                    }
                };
            }

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public int waitFor() throws InterruptedException {
                throw new InterruptedException("interrupted waiting for secret-tool");
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                throw new InterruptedException("interrupted waiting for secret-tool");
            }

            @Override
            public int exitValue() {
                return -1;
            }

            @Override
            public void destroy() {
                destroyed.set(true);
                unblockRead.countDown();
            }

            @Override
            public Process destroyForcibly() {
                destroy();
                return this;
            }

            @Override
            public boolean isAlive() {
                return !destroyed.get();
            }
        };
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> LinuxSecretToolKeychain.runProcess(interruptingProcess, 5L, observedFuture::set)
            ).isInstanceOf(InterruptedException.class);
        } finally {
            unblockRead.countDown();
            Thread.interrupted();
        }
        assertThat(destroyed.get()).isTrue();
        assertThat(observedFuture.get()).isNotNull();
        assertThat(observedFuture.get().isCancelled()).isTrue();

        MockEnvironment env = new MockEnvironment().withProperty("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");
        LinuxSecretToolKeychain interruptingKc = new LinuxSecretToolKeychain(env, true, (_, _) -> {
            throw new InterruptedException("lookup interrupted");
        });
        try {
            KeychainLookupResult res = interruptingKc.lookup("ssh-mcp", "prod");
            assertThat(res).isInstanceOf(KeychainLookupResult.Unavailable.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0952")
    @Test
    @DisplayName("WipeableByteBuffer starts with 4 KiB capacity, zeroes prior arrays on resize, and zeroes active array on wipe")
    void wipeableByteBufferZeroesOldBufferOnResizeAndActiveBufferOnWipe() throws java.io.IOException {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new LinuxSecretToolKeychain.WipeableByteBuffer(0))
            .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new LinuxSecretToolKeychain.WipeableByteBuffer(-1))
            .isInstanceOf(IllegalArgumentException.class);

        // Default buffer starts at 4096 bytes so typical tokens never reallocate
        LinuxSecretToolKeychain.WipeableByteBuffer defaultBuf = new LinuxSecretToolKeychain.WipeableByteBuffer();
        byte[] initialDefaultBacking = defaultBuf.backingArray();
        assertThat(initialDefaultBacking).hasSize(LinuxSecretToolKeychain.WipeableByteBuffer.DEFAULT_INITIAL_CAPACITY);
        byte[] typicalToken = "opermand-secret-bearer-token-longer-than-32-bytes-0123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        defaultBuf.write(typicalToken, typicalToken.length);
        assertThat(defaultBuf.backingArray()).isSameAs(initialDefaultBacking);
        assertThat(defaultBuf.toUtf8String()).isEqualTo(new String(typicalToken, java.nio.charset.StandardCharsets.UTF_8));
        defaultBuf.wipe();
        assertThat(initialDefaultBacking).containsOnly((byte) 0);
        assertThat(defaultBuf.size()).isZero();

        // Resizing past initial capacity explicitly zeroes the old backing array before releasing it
        LinuxSecretToolKeychain.WipeableByteBuffer smallBuf = new LinuxSecretToolKeychain.WipeableByteBuffer(16);
        byte[] firstBacking = smallBuf.backingArray();
        byte[] firstChunk = "0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        smallBuf.write(firstChunk, 0);
        assertThat(smallBuf.size()).isZero();
        smallBuf.write(firstChunk, firstChunk.length);
        assertThat(smallBuf.backingArray()).isSameAs(firstBacking);

        byte[] secondChunk = "-extended-secret-payload-beyond-initial-capacity".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        smallBuf.write(secondChunk, secondChunk.length);
        byte[] grownBacking = smallBuf.backingArray();
        assertThat(grownBacking).isNotSameAs(firstBacking);
        assertThat(firstBacking).containsOnly((byte) 0);
        assertThat(smallBuf.toUtf8String()).isEqualTo("0123456789abcdef-extended-secret-payload-beyond-initial-capacity");
        assertThat(smallBuf.size()).isEqualTo(firstChunk.length + secondChunk.length);

        smallBuf.wipe();
        assertThat(grownBacking).containsOnly((byte) 0);
        assertThat(smallBuf.size()).isZero();

        LinuxSecretToolKeychain.WipeableByteBuffer invalidUtf8 = new LinuxSecretToolKeychain.WipeableByteBuffer(8);
        invalidUtf8.write(new byte[] {(byte) 0xC3, (byte) 0x28}, 2);
        org.assertj.core.api.Assertions.assertThatThrownBy(invalidUtf8::toUtf8String)
            .isInstanceOf(java.io.IOException.class)
            .hasMessageContaining("valid UTF-8");
        invalidUtf8.wipe();
    }

    public static final class EchoDbusMain {
        static void main(String[] args) {
            System.out.println(System.getenv("DBUS_SESSION_BUS_ADDRESS"));
        }
    }

    public static final class LoudProcessMain {
        static void main(String[] args) {
            String errChunk = "E".repeat(4096);
            for (int i = 0; i < 40; i++) {
                System.err.println(errChunk);
            }
            System.out.print("OK-" + "A".repeat(140_000));
            System.out.flush();
        }
    }
}
