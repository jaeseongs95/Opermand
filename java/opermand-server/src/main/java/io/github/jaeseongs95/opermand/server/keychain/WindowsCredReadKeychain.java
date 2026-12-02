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
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;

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

    private static final int CRED_TYPE_GENERIC = 1;
    private static final int ERROR_NOT_FOUND = 1168;
    private static final int MAX_CREDENTIAL_BLOB_BYTES = 128 * 1024;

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
        if (resolveGetLastErrorHandle(CAPTURED_STATE_LAYOUT) == null) {
            return null;
        }
        try {
            SymbolLookup advapi32 = libraryLookup("Advapi32", Arena.global());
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
        } catch (Throwable ignored) {
            return null;
        }
    }

    static SymbolLookup libraryLookup(String name, Arena arena) throws Throwable {
        MethodHandle mh = MethodHandles.lookup().findStatic(
            SymbolLookup.class,
            "libraryLookup",
            MethodType.methodType(SymbolLookup.class, String.class, Arena.class)
        );
        return (SymbolLookup) mh.invoke(name, arena);
    }

    static MethodHandle downcallHandle(
        Linker linker,
        MemorySegment symbol,
        FunctionDescriptor descriptor,
        Linker.Option... options
    ) throws Throwable {
        MethodHandle mh = MethodHandles.lookup().findVirtual(
            Linker.class,
            "downcallHandle",
            MethodType.methodType(MethodHandle.class, MemorySegment.class, FunctionDescriptor.class, Linker.Option[].class)
        );
        return (MethodHandle) mh.asFixedArity().invoke(linker, symbol, descriptor, options);
    }

    static MemorySegment reinterpretSegment(MemorySegment segment, long newSize, Arena arena) throws Throwable {
        MethodHandle mh = MethodHandles.lookup().findVirtual(
            MemorySegment.class,
            "reinterpret",
            MethodType.methodType(MemorySegment.class, long.class, Arena.class, Consumer.class)
        );
        return (MemorySegment) mh.invoke(segment, newSize, arena, null);
    }

    @Override
    public KeychainLookupResult lookup(String service, String account) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(account, "account");
        KeychainLookupResult first = readTarget(service + "/" + account);
        if (first instanceof KeychainLookupResult.NotFound) {
            return readTarget(service + ":" + account);
        }
        return first;
    }

    private KeychainLookupResult readTarget(String targetName) {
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
            try {
                MemorySegment cred = reinterpretSegment(credRawPtr, CREDENTIAL_W_LAYOUT.byteSize(), arena);
                int blobSize = (int) BLOB_SIZE_HANDLE.get(cred, 0L);
                if (blobSize <= 0 || blobSize > MAX_CREDENTIAL_BLOB_BYTES) {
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
            } finally {
                credFree.invokeExact(credRawPtr);
            }
        } catch (Throwable t) {
            return new KeychainLookupResult.Unavailable("Windows Credential Manager lookup failed: " + t.getClass().getSimpleName());
        }
    }

    static MemorySegment allocateWideString(Arena arena, String value) {
        byte[] utf16 = (value + "\0").getBytes(StandardCharsets.UTF_16LE);
        MemorySegment segment = arena.allocate(utf16.length, 2);
        segment.copyFrom(MemorySegment.ofArray(utf16));
        return segment;
    }

    static String decodeCredentialBlob(byte[] bytes) {
        String text = looksLikeUtf16Le(bytes)
            ? new String(bytes, StandardCharsets.UTF_16LE)
            : new String(bytes, StandardCharsets.UTF_8);
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\0') {
            end--;
        }
        return text.substring(0, end);
    }

    private static boolean looksLikeUtf16Le(byte[] bytes) {
        if (bytes.length < 2 || (bytes.length & 1) != 0) {
            return false;
        }
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }
}
