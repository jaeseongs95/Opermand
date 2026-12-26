package io.github.jaeseongs95.opermand.server.keychain;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class KeychainCoverageTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0939")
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
            if (Thread.interrupted()) {
                // Ensure test worker thread exits with a cleared interrupt status.
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0940")
    @Test
    @DisplayName("WindowsCredReadKeychain.decodeCredentialBlob handles even/odd UTF-8 without NULs, 1-byte blobs, and NUL-only blobs")
    void windowsCredReadDecodeBoundaries() {
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("abcd".getBytes(StandardCharsets.UTF_8))).isEqualTo("abcd");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("x".getBytes(StandardCharsets.UTF_8))).isEqualTo("x");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(new byte[] {0, 0})).isEmpty();
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(new byte[0])).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0941")
    @Test
    @Tag("fs-acl")
    @DisplayName("WindowsCredReadKeychain reports Unavailable when Win32 CredReadW returns a non-NOT_FOUND error")
    void windowsCredReadWin32ParameterError() {
        WindowsCredReadKeychain keychain = WindowsCredReadKeychain.tryCreate();
        assertThat(keychain).isNotNull();
        assertThat(keychain.lookup("svc-" + "x".repeat(40_000), "acct"))
            .isInstanceOf(KeychainLookupResult.Unavailable.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0942")
    @Test
    @DisplayName("LinuxSecretToolKeychain.runProcess and readBoundedUtf8 capture output, enforce timeout, and cap stdout size")
    void linuxSecretToolProcessAndBoundedRead() throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        LinuxSecretToolKeychain.CommandOutput ok = LinuxSecretToolKeychain.runProcess(List.of(javaBin, "-version"), 15L);
        assertThat(ok.timedOut()).isFalse();
        assertThat(ok.exitCode()).isZero();

        LinuxSecretToolKeychain.CommandOutput timedOut = LinuxSecretToolKeychain.runProcess(
            List.of(javaBin, "-XshowSettings:properties", "-version"), 0L
        );
        assertThat(timedOut.timedOut()).isTrue();
        assertThat(timedOut.exitCode()).isEqualTo(-1);

        String shortText = LinuxSecretToolKeychain.readBoundedUtf8(new ByteArrayInputStream("hello\n".getBytes(StandardCharsets.UTF_8)));
        assertThat(shortText).isEqualTo("hello\n");

        byte[] oversized = new byte[130 * 1024];
        java.util.Arrays.fill(oversized, (byte) 'a');
        String capped = LinuxSecretToolKeychain.readBoundedUtf8(new ByteArrayInputStream(oversized));
        assertThat(capped).hasSize(128 * 1024);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0943")
    @Test
    @DisplayName("KeychainConfiguration.selectProvider chooses Windows, POSIX Linux, or UNAVAILABLE in order")
    void keychainConfigurationSelectsProviderByCapability() {
        MockEnvironment env = new MockEnvironment();
        WindowsCredReadKeychain win = WindowsCredReadKeychain.tryCreate();
        if (win != null) {
            assertThat(KeychainConfiguration.selectProvider(win, true, env)).isSameAs(win);
        }
        assertThat(KeychainConfiguration.selectProvider(null, true, env))
            .isInstanceOf(LinuxSecretToolKeychain.class);
        assertThat(KeychainConfiguration.selectProvider(null, false, env))
            .isSameAs(KeychainCredentialProvider.UNAVAILABLE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0944")
    @Test
    @DisplayName("WindowsCredReadKeychain handles null credential pointer, oversized blob, null blob pointer, and native handle throw")
    void windowsCredReadDefensiveBranches() throws Throwable {
        StructLayout layout = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("Flags"),
            ValueLayout.JAVA_INT.withName("Type"),
            ValueLayout.ADDRESS.withName("TargetName"),
            ValueLayout.ADDRESS.withName("Comment"),
            ValueLayout.JAVA_LONG.withName("LastWritten"),
            ValueLayout.JAVA_INT.withName("CredentialBlobSize"),
            MemoryLayout.paddingLayout(4),
            ValueLayout.ADDRESS.withName("CredentialBlob"),
            ValueLayout.JAVA_INT.withName("Persist"),
            ValueLayout.JAVA_INT.withName("AttributeCount"),
            ValueLayout.ADDRESS.withName("Attributes"),
            ValueLayout.ADDRESS.withName("TargetAlias"),
            ValueLayout.ADDRESS.withName("UserName")
        );
        VarHandle blobSize = layout.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlobSize"));
        VarHandle blobPtr = layout.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlob"));

        AtomicInteger freeCount = new AtomicInteger();
        MethodHandle freeStub = MethodHandles.lookup().findStatic(
            KeychainCoverageTest.class, "stubFree", MethodType.methodType(void.class, AtomicInteger.class, MemorySegment.class)
        ).bindTo(freeCount);

        // 1. CredReadW returns ok=1 but leaves outCredPtr == NULL -> NotFound (no free)
        MethodHandle readNullCred = MethodHandles.lookup().findStatic(
            KeychainCoverageTest.class, "stubReadSegment",
            MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
        ).bindTo(MemorySegment.NULL);
        assertThat(new WindowsCredReadKeychain(readNullCred, freeStub).lookup("svc", "acct"))
            .isInstanceOf(KeychainLookupResult.NotFound.class);
        assertThat(freeCount.get()).isZero();

        try (Arena arena = Arena.ofConfined()) {
            // 2. Oversized blob (> 128 KiB) -> Unavailable (fail-closed) and credFree called
            MemorySegment oversizedCred = arena.allocate(layout);
            blobSize.set(oversizedCred, 0L, 128 * 1024 + 1);
            blobPtr.set(oversizedCred, 0L, arena.allocate(8));
            MethodHandle readOversized = MethodHandles.lookup().findStatic(
                KeychainCoverageTest.class, "stubReadSegment",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
            ).bindTo(oversizedCred);
            assertThat(new WindowsCredReadKeychain(readOversized, freeStub).lookup("svc", "acct"))
                .isInstanceOf(KeychainLookupResult.Unavailable.class);
            assertThat(freeCount.get()).isGreaterThanOrEqualTo(1);

            // 3. Positive blobSize with NULL CredentialBlob pointer -> NotFound and credFree called
            int before = freeCount.get();
            MemorySegment nullBlobCred = arena.allocate(layout);
            blobSize.set(nullBlobCred, 0L, 16);
            blobPtr.set(nullBlobCred, 0L, MemorySegment.NULL);
            MethodHandle readNullBlob = MethodHandles.lookup().findStatic(
                KeychainCoverageTest.class, "stubReadSegment",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
            ).bindTo(nullBlobCred);
            assertThat(new WindowsCredReadKeychain(readNullBlob, freeStub).lookup("svc", "acct"))
                .isInstanceOf(KeychainLookupResult.NotFound.class);
            assertThat(freeCount.get()).isGreaterThan(before);
        }

        // 4. Native handle throws exception -> Unavailable
        MethodHandle readThrows = MethodHandles.lookup().findStatic(
            KeychainCoverageTest.class, "stubReadThrows",
            MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
        );
        assertThat(new WindowsCredReadKeychain(readThrows, freeStub).lookup("svc", "acct"))
            .isInstanceOf(KeychainLookupResult.Unavailable.class);

        // 5. Capture state layout resolution handles both non-Windows (errno-only) and Windows (GetLastError) layouts
        StructLayout errnoOnly = MemoryLayout.structLayout(ValueLayout.JAVA_INT.withName("errno"));
        assertThat(WindowsCredReadKeychain.resolveGetLastErrorHandle(errnoOnly)).isNull();
        StructLayout withGetLastError = MemoryLayout.structLayout(ValueLayout.JAVA_INT.withName("GetLastError"));
        assertThat(WindowsCredReadKeychain.resolveGetLastErrorHandle(withGetLastError)).isNotNull();
    }

    private static int stubReadSegment(MemorySegment toWrite, MemorySegment state, MemorySegment target, int type, int flags, MemorySegment outPtr) {
        outPtr.set(ValueLayout.ADDRESS, 0L, toWrite);
        return 1;
    }

    private static int stubReadThrows(MemorySegment state, MemorySegment target, int type, int flags, MemorySegment outPtr) {
        throw new IllegalStateException("simulated FFM fault");
    }

    private static void stubFree(AtomicInteger counter, MemorySegment ptr) {
        counter.incrementAndGet();
    }
}
