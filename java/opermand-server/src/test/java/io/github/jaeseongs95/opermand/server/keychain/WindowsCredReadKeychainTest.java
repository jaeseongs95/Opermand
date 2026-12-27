package io.github.jaeseongs95.opermand.server.keychain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies {@link WindowsCredReadKeychain} against the real Windows Credential Manager via JDK 25 FFM
 * ({@code Advapi32.dll!CredWriteW} / {@code CredReadW} / {@code CredDeleteW}) when {@code Advapi32} is present.
 */
@VeridgerKind("SEC")
class WindowsCredReadKeychainTest {

    private static final int CRED_TYPE_GENERIC = 1;
    private static final int CRED_PERSIST_SESSION = 1;

    private static final StructLayout CREDENTIAL_W_LAYOUT = MemoryLayout.structLayout(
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

    private static final VarHandle TYPE = CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("Type"));
    private static final VarHandle TARGET_NAME = CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("TargetName"));
    private static final VarHandle BLOB_SIZE = CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlobSize"));
    private static final VarHandle BLOB = CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlob"));
    private static final VarHandle PERSIST = CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("Persist"));

    @VeridgerCase("SSH_PORTAL-TC-SEC-0953")
    @Test
    @Tag("fs-acl")
    @DisplayName("Real Windows Credential Manager FFM roundtrip reads UTF-16LE secret and returns NotFound after delete")
    void realWindowsCredentialManagerRoundtrip() throws Throwable {
        WindowsCredReadKeychain keychain = WindowsCredReadKeychain.tryCreate();
        assertThat(keychain).as("Advapi32.dll available on Windows").isNotNull();

        SymbolLookup advapi32 = WindowsCredReadKeychain.libraryLookup(Arena.global());
        Linker linker = Linker.nativeLinker();
        MethodHandle credWriteW = WindowsCredReadKeychain.downcallHandle(
            linker,
            advapi32.find("CredWriteW").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
        );
        MethodHandle credDeleteW = WindowsCredReadKeychain.downcallHandle(
            linker,
            advapi32.find("CredDeleteW").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        );

        String service = "opermand-test-" + UUID.randomUUID();
        String account = "prod-ssh";
        String target = service + "/" + account;
        String secretText = "win-cred-secret-!@#42";

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment targetWide = WindowsCredReadKeychain.allocateWideString(arena, target);
            byte[] secretBytes = secretText.getBytes(StandardCharsets.UTF_16LE);
            MemorySegment blobSeg = arena.allocate(secretBytes.length);
            blobSeg.copyFrom(MemorySegment.ofArray(secretBytes));

            MemorySegment cred = arena.allocate(CREDENTIAL_W_LAYOUT);
            TYPE.set(cred, 0L, CRED_TYPE_GENERIC);
            TARGET_NAME.set(cred, 0L, targetWide);
            BLOB_SIZE.set(cred, 0L, secretBytes.length);
            BLOB.set(cred, 0L, blobSeg);
            PERSIST.set(cred, 0L, CRED_PERSIST_SESSION);

            int written = (int) credWriteW.invokeExact(cred, 0);
            assertThat(written).as("CredWriteW should succeed").isNotZero();
            try {
                KeychainLookupResult found = keychain.lookup(service, account);
                assertThat(found).isInstanceOf(KeychainLookupResult.Found.class);
                char[] revealed = ((KeychainLookupResult.Found) found).secret().reveal();
                assertThat(new String(revealed)).isEqualTo(secretText);
            } finally {
                int deleted = (int) credDeleteW.invokeExact(targetWide, CRED_TYPE_GENERIC, 0);
                assertThat(deleted).isNotZero();
            }
        }

        assertThat(keychain.lookup(service, account)).isInstanceOf(KeychainLookupResult.NotFound.class);

        // Zero-length blob, NUL-only blob, and colon fallback target
        writeAndAssertCred(keychain, credWriteW, credDeleteW, service, "empty-blob", service + "/empty-blob", new byte[0], KeychainLookupResult.NotFound.class);
        writeAndAssertCred(keychain, credWriteW, credDeleteW, service, "nul-blob", service + "/nul-blob", new byte[] {0, 0}, KeychainLookupResult.NotFound.class);
        writeAndAssertCred(keychain, credWriteW, credDeleteW, service, "colon-acct", service + ":colon-acct",
            "colon-secret".getBytes(StandardCharsets.UTF_16LE), KeychainLookupResult.Found.class);
    }

    private static void writeAndAssertCred(
        WindowsCredReadKeychain keychain,
        MethodHandle credWriteW,
        MethodHandle credDeleteW,
        String service,
        String account,
        String targetName,
        byte[] blobBytes,
        Class<? extends KeychainLookupResult> expectedType
    ) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment targetWide = WindowsCredReadKeychain.allocateWideString(arena, targetName);
            MemorySegment blobSeg = blobBytes.length == 0 ? MemorySegment.NULL : arena.allocate(blobBytes.length);
            if (blobBytes.length > 0) {
                blobSeg.copyFrom(MemorySegment.ofArray(blobBytes));
            }
            MemorySegment cred = arena.allocate(CREDENTIAL_W_LAYOUT);
            TYPE.set(cred, 0L, CRED_TYPE_GENERIC);
            TARGET_NAME.set(cred, 0L, targetWide);
            BLOB_SIZE.set(cred, 0L, blobBytes.length);
            BLOB.set(cred, 0L, blobSeg);
            PERSIST.set(cred, 0L, CRED_PERSIST_SESSION);
            int written = (int) credWriteW.invokeExact(cred, 0);
            assertThat(written).isNotZero();
            try {
                assertThat(keychain.lookup(service, account)).isInstanceOf(expectedType);
            } finally {
                int deleted = (int) credDeleteW.invokeExact(targetWide, CRED_TYPE_GENERIC, 0);
                assertThat(deleted).isNotZero();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0954")
    @Test
    @DisplayName("decodeCredentialBlob handles UTF-16LE (including non-ASCII Hangul without 0x00 bytes), BOM, and UTF-8 payloads")
    void decodesUtf16LeAndUtf8() {
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("hello-16\0".getBytes(StandardCharsets.UTF_16LE))).isEqualTo("hello-16");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("hello-8".getBytes(StandardCharsets.UTF_8))).isEqualTo("hello-8");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("한글비밀번호".getBytes(StandardCharsets.UTF_16LE)))
            .isEqualTo("한글비밀번호");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("한글비밀UTF8".getBytes(StandardCharsets.UTF_8)))
            .isEqualTo("한글비밀UTF8");
        byte[] bomValid = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'o', 'k', '!'};
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(bomValid)).isEqualTo("ok!");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob("한".getBytes(StandardCharsets.UTF_8))).isEqualTo("한");
        assertThat(WindowsCredReadKeychain.decodeCredentialBlob(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF})).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0955")
    @Test
    @DisplayName("decodeCredentialBlob and lookup fail closed on malformed UTF-8 BOM and odd-length blobs")
    void rejectsMalformedUtf8BomAndOddLengthBlobs() throws Throwable {
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xC3, 0x28}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0x80}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xC3, 0x28, 0x41}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0x80}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xE2, (byte) 0x82, 0x41}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xFF, (byte) 0xFE, 0x41, 0x00, 0x42}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-16LE");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00, (byte) 0xD8, 0x41, 0x00}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-16LE");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {0x00, (byte) 0xD8, 0x00, 0x00, 0x41, 0x00}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-16LE");
        assertThatThrownBy(() -> WindowsCredReadKeychain.decodeCredentialBlob(
            new byte[] {0x00, (byte) 0xD8, 0x41, 0x00}
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-16LE");

        java.util.concurrent.atomic.AtomicInteger freeCount = new java.util.concurrent.atomic.AtomicInteger();
        try (Arena arena = Arena.ofConfined()) {
            byte[] badBomBlob = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xC3, 0x28};
            MemorySegment blobSeg = arena.allocate(badBomBlob.length);
            blobSeg.copyFrom(MemorySegment.ofArray(badBomBlob));
            MemorySegment cred = arena.allocate(CREDENTIAL_W_LAYOUT);
            TYPE.set(cred, 0L, CRED_TYPE_GENERIC);
            BLOB_SIZE.set(cred, 0L, badBomBlob.length);
            BLOB.set(cred, 0L, blobSeg);
            MethodHandle readStub = MethodHandles.lookup().findStatic(
                WindowsCredReadKeychainTest.class,
                "returnStubCredential",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
            ).bindTo(cred);
            MethodHandle freeStub = MethodHandles.lookup().findStatic(
                WindowsCredReadKeychainTest.class,
                "countStubFree",
                MethodType.methodType(void.class, java.util.concurrent.atomic.AtomicInteger.class, MemorySegment.class)
            ).bindTo(freeCount);

            WindowsCredReadKeychain kc = new WindowsCredReadKeychain(readStub, freeStub);
            assertThat(kc.lookup("svc", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);
            assertThat(freeCount.get()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0956")
    @Test
    @DisplayName("rejects NUL/control characters in service/account and allocateWideString")
    void rejectsControlCharsAndNul() {
        WindowsCredReadKeychain kc = new WindowsCredReadKeychain(null, null);
        assertThat(kc.lookup("svc\0bad", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(kc.lookup("svc", "acct\nbad")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(kc.lookup("svc/evil", "acct")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        assertThat(kc.lookup("svc", "acct:evil")).isInstanceOf(KeychainLookupResult.Unavailable.class);
        try (Arena arena = Arena.ofConfined()) {
            assertThatThrownBy(() -> WindowsCredReadKeychain.allocateWideString(arena, "a\0b"))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0957")
    @Test
    @DisplayName("resolveGetLastErrorHandle returns null when GetLastError is absent (Linux/macOS captured state)")
    void resolvesNullWhenGetLastErrorAbsent() {
        StructLayout linuxLayout = MemoryLayout.structLayout(ValueLayout.JAVA_INT.withName("errno"));
        assertThat(WindowsCredReadKeychain.resolveGetLastErrorHandle(linuxLayout)).isNull();
        assertThat(WindowsCredReadKeychain.tryCreate(linuxLayout, () -> {
            throw new AssertionError("must not invoke lookup when GetLastError is absent");
        })).isNull();

        StructLayout winLayout = MemoryLayout.structLayout(ValueLayout.JAVA_INT.withName("GetLastError"));
        assertThat(WindowsCredReadKeychain.resolveGetLastErrorHandle(winLayout)).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0958")
    @Test
    @DisplayName("tryCreate and lookup propagate JVM Error instead of swallowing it as null or Unavailable")
    void propagatesJvmErrorsInsteadOfSwallowing() throws Exception {
        StructLayout winLayout = MemoryLayout.structLayout(ValueLayout.JAVA_INT.withName("GetLastError"));
        assertThat(WindowsCredReadKeychain.tryCreate(winLayout, () -> {
            throw new UnsatisfiedLinkError("missing Advapi32");
        })).isNull();
        assertThat(WindowsCredReadKeychain.tryCreate(winLayout, () -> {
            throw new IllegalArgumentException("library lookup unavailable");
        })).isNull();
        assertThatThrownBy(() -> WindowsCredReadKeychain.tryCreate(winLayout, () -> {
            throw new AssertionError("fatal-vm-check");
        })).isInstanceOf(AssertionError.class).hasMessage("fatal-vm-check");

        MethodHandle throwingErrorHandle = MethodHandles.lookup().findStatic(
            WindowsCredReadKeychainTest.class,
            "throwAssertionErrorOnCredRead",
            MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
        );
        WindowsCredReadKeychain errorKeychain = new WindowsCredReadKeychain(throwingErrorHandle, null);
        assertThatThrownBy(() -> errorKeychain.lookup("svc", "acct"))
            .isInstanceOf(AssertionError.class)
            .hasMessage("simulated-native-error");

        MethodHandle throwingRuntimeHandle = MethodHandles.lookup().findStatic(
            WindowsCredReadKeychainTest.class,
            "throwIllegalStateOnCredRead",
            MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class, int.class, MemorySegment.class)
        );
        WindowsCredReadKeychain runtimeFailKeychain = new WindowsCredReadKeychain(throwingRuntimeHandle, null);
        assertThat(runtimeFailKeychain.lookup("svc", "acct"))
            .isInstanceOf(KeychainLookupResult.Unavailable.class);
    }

    private static int throwAssertionErrorOnCredRead(
        MemorySegment state, MemorySegment target, int type, int flags, MemorySegment outCred
    ) {
        throw new AssertionError("simulated-native-error");
    }

    private static int throwIllegalStateOnCredRead(
        MemorySegment state, MemorySegment target, int type, int flags, MemorySegment outCred
    ) {
        throw new IllegalStateException("simulated-runtime-fault");
    }

    private static int returnStubCredential(
        MemorySegment toWrite, MemorySegment state, MemorySegment target, int type, int flags, MemorySegment outCred
    ) {
        outCred.set(ValueLayout.ADDRESS, 0L, toWrite);
        return 1;
    }

    private static void countStubFree(java.util.concurrent.atomic.AtomicInteger counter, MemorySegment ptr) {
        counter.incrementAndGet();
    }
}
