package io.github.jaeseongs95.opermand.server.keychain;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Windows Credential Manager adapter using JDK 25 Foreign Function & Memory (FFM) bindings for
 * {@code Advapi32.dll!CredReadW} and {@code CredFree} with zero external dependencies.
 * Platform availability is detected purely by native library capability ({@code SymbolLookup.libraryLookup("Advapi32", ...)}),
 * never by inspecting {@code os.name}.
 */
public final class WindowsCredReadKeychain implements KeychainCredentialProvider {

    private static final Logger LOG = LoggerFactory.getLogger(WindowsCredReadKeychain.class);
    private static final int CRED_TYPE_GENERIC = 1;
    private static final int ERROR_NOT_FOUND = 1168;
    private static final int MAX_CREDENTIAL_BLOB_BYTES = 128 * 1024;

    private static final StructLayout CREDENTIAL_W_LAYOUT = buildCredentialWLayout();

    private static StructLayout buildCredentialWLayout() {
        java.util.List<MemoryLayout> fields = new java.util.ArrayList<>();
        fields.add(ValueLayout.JAVA_INT.withName("Flags"));
        fields.add(ValueLayout.JAVA_INT.withName("Type"));
        fields.add(ValueLayout.ADDRESS.withName("TargetName"));
        fields.add(ValueLayout.ADDRESS.withName("Comment"));
        fields.add(ValueLayout.JAVA_LONG.withName("LastWritten"));
        fields.add(ValueLayout.JAVA_INT.withName("CredentialBlobSize"));
        if (ValueLayout.ADDRESS.byteAlignment() > ValueLayout.JAVA_INT.byteSize()) {
            fields.add(MemoryLayout.paddingLayout(ValueLayout.ADDRESS.byteAlignment() - ValueLayout.JAVA_INT.byteSize()));
        }
        fields.add(ValueLayout.ADDRESS.withName("CredentialBlob"));
        fields.add(ValueLayout.JAVA_INT.withName("Persist"));
        fields.add(ValueLayout.JAVA_INT.withName("AttributeCount"));
        fields.add(ValueLayout.ADDRESS.withName("Attributes"));
        fields.add(ValueLayout.ADDRESS.withName("TargetAlias"));
        fields.add(ValueLayout.ADDRESS.withName("UserName"));
        return MemoryLayout.structLayout(fields.toArray(MemoryLayout[]::new));
    }

    private static final VarHandle BLOB_SIZE_HANDLE =
        CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlobSize"));
    private static final VarHandle BLOB_PTR_HANDLE =
        CREDENTIAL_W_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("CredentialBlob"));

    private static final StructLayout CAPTURED_STATE_LAYOUT = Linker.Option.captureStateLayout();

    private final MethodHandle credReadW;
    private final MethodHandle credFree;
    private final VarHandle getLastErrorHandle;

    WindowsCredReadKeychain(MethodHandle credReadW, MethodHandle credFree) {
        this.credReadW = credReadW;
        this.credFree = credFree;
        this.getLastErrorHandle = resolveGetLastErrorHandle(CAPTURED_STATE_LAYOUT);
    }

    static VarHandle resolveGetLastErrorHandle(StructLayout layout) {
        boolean hasGetLastError = layout.memberLayouts().stream()
            .anyMatch(m -> "GetLastError".equals(m.name().orElse("")));
        return hasGetLastError
            ? layout.varHandle(MemoryLayout.PathElement.groupElement("GetLastError"))
            : null;
    }

    /** Attempts to bind {@code Advapi32.dll} via FFM; returns {@code null} when running on a non-Windows host. */
    public static WindowsCredReadKeychain tryCreate() {
        return tryCreate(CAPTURED_STATE_LAYOUT, () -> libraryLookup(Arena.global()));
    }

    static WindowsCredReadKeychain tryCreate(StructLayout capturedStateLayout, Supplier<SymbolLookup> lookupSupplier) {
        if (resolveGetLastErrorHandle(capturedStateLayout) == null) {
            return null;
        }
        try {
            SymbolLookup advapi32 = lookupSupplier.get();
            MemorySegment readAddr = advapi32.find("CredReadW").orElse(null);
            MemorySegment freeAddr = advapi32.find("CredFree").orElse(null);
            if (readAddr == null || freeAddr == null) {
                return null;
            }
            Linker linker = Linker.nativeLinker();
            MethodHandle credReadW = downcallHandle(
                linker,
                readAddr,
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS
                ),
                Linker.Option.captureCallState("GetLastError")
            );
            MethodHandle credFree = downcallHandle(
                linker,
                freeAddr,
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
            );
            return new WindowsCredReadKeychain(credReadW, credFree);
        } catch (UnsatisfiedLinkError | IllegalArgumentException | UnsupportedOperationException
                 | IllegalCallerException | IllegalStateException ex) {
            LOG.debug("Windows Credential Manager FFM binding unavailable", ex);
            return null;
        }
    }

    /**
     * Wraps the JDK 25 JEP 472 {@code @Restricted} FFM library lookup; Java 25 provides no non-restricted API for loading native libraries.
     */
    @SuppressWarnings("restricted")
    static SymbolLookup libraryLookup(Arena arena) {
        return SymbolLookup.libraryLookup("Advapi32", arena);
    }

    /**
     * Wraps the JDK 25 JEP 472 {@code @Restricted} FFM downcall binding; Java 25 provides no non-restricted API for native function handles.
     */
    @SuppressWarnings("restricted")
    static MethodHandle downcallHandle(
        Linker linker,
        MemorySegment symbol,
        FunctionDescriptor descriptor,
        Linker.Option... options
    ) {
        return linker.downcallHandle(symbol, descriptor, options);
    }

    /**
     * Wraps the JDK 25 JEP 472 {@code @Restricted} FFM pointer reinterpretation; Java 25 provides no non-restricted API for sizing native pointers.
     */
    @SuppressWarnings("restricted")
    static MemorySegment reinterpretSegment(MemorySegment segment, long newSize, Arena arena) {
        return segment.reinterpret(newSize, arena, null);
    }

    @Override
    public KeychainLookupResult lookup(String service, String account) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(account, "account");
        if (isUnsafeTargetComponent(service) || isUnsafeTargetComponent(account)) {
            return new KeychainLookupResult.Unavailable("Invalid Windows keychain attribute value");
        }
        KeychainLookupResult first = readTarget(service + "/" + account);
        if (first instanceof KeychainLookupResult.NotFound) {
            return readTarget(service + ":" + account);
        }
        return first;
    }

    private static boolean isUnsafeTargetComponent(String value) {
        if (value.isBlank()) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == ':') {
                return true;
            }
        }
        return false;
    }

    private KeychainLookupResult readTarget(String targetName) {
        try {
            return readTargetWithArena(targetName);
        } catch (Error err) {
            throw err;
        } catch (Throwable t) {
            LOG.warn("Windows Credential Manager lookup failed ({})", t.getClass().getSimpleName());
            return new KeychainLookupResult.Unavailable("Windows Credential Manager lookup failed: " + t.getClass().getSimpleName());
        }
    }

    private KeychainLookupResult readTargetWithArena(String targetName) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment targetWide = allocateWideString(arena, targetName);
            MemorySegment outCredPtr = arena.allocate(ValueLayout.ADDRESS);
            MemorySegment capturedState = arena.allocate(CAPTURED_STATE_LAYOUT);
            int ok = (int) credReadW.invokeExact(capturedState, targetWide, CRED_TYPE_GENERIC, 0, outCredPtr);
            if (ok == 0) {
                if (getLastErrorHandle == null) {
                    return new KeychainLookupResult.Unavailable("CredReadW failed (GetLastError unavailable)");
                }
                int lastError = (int) getLastErrorHandle.get(capturedState, 0L);
                if (lastError == ERROR_NOT_FOUND) {
                    return new KeychainLookupResult.NotFound();
                }
                return new KeychainLookupResult.Unavailable("CredReadW failed with Win32 error " + lastError);
            }
            MemorySegment credRawPtr = outCredPtr.get(ValueLayout.ADDRESS, 0);
            if (credRawPtr.equals(MemorySegment.NULL)) {
                return new KeychainLookupResult.NotFound();
            }
            Throwable primary = null;
            try {
                MemorySegment cred = reinterpretSegment(credRawPtr, CREDENTIAL_W_LAYOUT.byteSize(), arena);
                int blobSize = (int) BLOB_SIZE_HANDLE.get(cred, 0L);
                if (blobSize < 0 || blobSize > MAX_CREDENTIAL_BLOB_BYTES) {
                    return new KeychainLookupResult.Unavailable(
                        "Windows Credential blob size out of bounds (" + blobSize + " bytes)");
                }
                if (blobSize == 0) {
                    return new KeychainLookupResult.NotFound();
                }
                MemorySegment blobPtr = (MemorySegment) BLOB_PTR_HANDLE.get(cred, 0L);
                if (blobPtr.equals(MemorySegment.NULL)) {
                    return new KeychainLookupResult.NotFound();
                }
                byte[] bytes = reinterpretSegment(blobPtr, blobSize, arena).toArray(ValueLayout.JAVA_BYTE);
                try {
                    String decoded = decodeCredentialBlob(bytes);
                    if (decoded.isEmpty()) {
                        return new KeychainLookupResult.NotFound();
                    }
                    return new KeychainLookupResult.Found(SecretValue.of(decoded));
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            } catch (Throwable ex) {
                primary = ex;
                throw ex;
            } finally {
                if (primary != null) {
                    try {
                        credFree.invokeExact(credRawPtr);
                    } catch (Throwable cleanup) {
                        primary.addSuppressed(cleanup);
                    }
                } else {
                    credFree.invokeExact(credRawPtr);
                }
            }
        }
    }

    static MemorySegment allocateWideString(Arena arena, String value) {
        Objects.requireNonNull(value, "value");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Windows Credential target name must not contain NUL or control characters");
            }
        }
        byte[] utf16 = (value + "\0").getBytes(StandardCharsets.UTF_16LE);
        MemorySegment segment = arena.allocate(utf16.length, 2);
        segment.copyFrom(MemorySegment.ofArray(utf16));
        return segment;
    }

    static String decodeCredentialBlob(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String text = decodeLossless(bytes);
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\0') {
            end--;
        }
        return text.substring(0, end);
    }

    private static String decodeLossless(byte[] bytes) {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return decodeUtf16LeStrict(bytes, 2, bytes.length - 2);
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return decodeUtf8Strict(bytes, 3, bytes.length - 3);
        }
        if ((bytes.length & 1) != 0) {
            return decodeUtf8Strict(bytes, 0, bytes.length);
        }
        boolean hasNul = false;
        boolean allAscii = true;
        for (byte b : bytes) {
            if (b == 0) {
                hasNul = true;
            }
            if ((b & 0x80) != 0) {
                allAscii = false;
            }
        }
        if (hasNul) {
            return decodeUtf16LeStrict(bytes, 0, bytes.length);
        }
        if (allAscii) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        // Even-length non-ASCII without 0x00 bytes: distinguish UTF-8 vs UTF-16LE (e.g., Hangul U+AC00–D7AF).
        try {
            return tryDecodeUtf8Strict(bytes, 0, bytes.length);
        } catch (CharacterCodingException notUtf8) {
            return decodeUtf16LeStrict(bytes, 0, bytes.length);
        }
    }

    private static String decodeUtf16LeStrict(byte[] bytes, int offset, int length) {
        if ((length & 1) != 0) {
            throw new IllegalArgumentException("Windows Credential blob is not valid UTF-16LE");
        }
        CharsetDecoder strictUtf16Le = StandardCharsets.UTF_16LE.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer decoded = null;
        try {
            decoded = strictUtf16Le.decode(ByteBuffer.wrap(bytes, offset, length));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Windows Credential blob is not valid UTF-16LE", ex);
        } finally {
            if (decoded != null && decoded.hasArray()) {
                Arrays.fill(decoded.array(), '\0');
            }
        }
    }

    private static String decodeUtf8Strict(byte[] bytes, int offset, int length) {
        try {
            return tryDecodeUtf8Strict(bytes, offset, length);
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Windows Credential blob is not valid UTF-8", ex);
        }
    }

    private static String tryDecodeUtf8Strict(byte[] bytes, int offset, int length) throws CharacterCodingException {
        CharsetDecoder strictUtf8 = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer decoded = null;
        try {
            decoded = strictUtf8.decode(ByteBuffer.wrap(bytes, offset, length));
            return decoded.toString();
        } finally {
            if (decoded != null && decoded.hasArray()) {
                Arrays.fill(decoded.array(), '\0');
            }
        }
    }
}
