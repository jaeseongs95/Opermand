package io.github.jaeseongs95.opermand.server.secret;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretProvider;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Resolves {@code secret://file/<name>} references from {@code BRIDGE_SECRET_STORE_DIR}.
 * Enforces owner-only directory and file permissions, same owner as the directory, no symbolic links, bounded size,
 * strict UTF-8 decoding, and zeroing of transient byte buffers without leaking secret values.
 */
public class LocalFileSecretStore implements SecretProvider {

    public static final String SCHEME = "file";
    public static final int MAX_SECRET_BYTES = 65_536;

    private static final Set<PosixFilePermission> GROUP_AND_OTHERS = Set.of(
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_WRITE,
        PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ,
        PosixFilePermission.OTHERS_WRITE,
        PosixFilePermission.OTHERS_EXECUTE
    );

    private final Path storeDir;
    private final PrivateStorages privateStorages;

    public LocalFileSecretStore(Path storeDir) {
        this(storeDir, defaultPrivateStorages());
    }

    public LocalFileSecretStore(Path storeDir, PrivateStorages privateStorages) {
        this.storeDir = storeDir;
        this.privateStorages = Objects.requireNonNull(privateStorages, "privateStorages");
    }

    private static PrivateStorages defaultPrivateStorages() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    @Override
    public String provider() {
        return SCHEME;
    }

    @Override
    public SecretValue resolve(SecretReference reference) {
        Objects.requireNonNull(reference, "reference");
        if (!SCHEME.equals(reference.provider())) {
            throw new SecretResolutionException(reference, "Expected provider '" + SCHEME + "'");
        }
        if (storeDir == null) {
            throw new SecretResolutionException(reference, "BRIDGE_SECRET_STORE_DIR is not configured");
        }
        String name = reference.name();
        if (name.contains("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new SecretResolutionException(reference, "Secret name must not contain path separators or traversal segments");
        }
        try {
            PrivateFileVault.requireLocalPath(storeDir);
        } catch (UnsafeStorageException ex) {
            throw new SecretResolutionException(reference, "UNC network share and Win32 device paths are not permitted in secret store", ex);
        }
        try {
            PrivateFileVault.requireNoLinkOrReparseInChain(storeDir);
        } catch (IOException | UnsafeStorageException ex) {
            throw new SecretResolutionException(reference, "Symbolic links and NTFS junctions are not permitted in secret store", ex);
        }
        if (!Files.exists(storeDir, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(storeDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretResolutionException(reference, "Secret store directory does not exist or is not a regular directory");
        }
        try {
            new PrivateFileVault(privateStorages).requireDirectoryNonLink(storeDir);
        } catch (UnsafeStorageException ex) {
            throw new SecretResolutionException(reference, "Symbolic links and NTFS junctions are not permitted in secret store", ex);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Secret store directory does not exist or is not a regular directory", ex);
        }
        Path root;
        try {
            root = storeDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Unable to inspect secret store directory (" + ex.getClass().getSimpleName() + ")", ex);
        }
        verifyOwnerOnlyDirectory(root, reference);

        Path candidate = root.resolve(name).normalize();
        if (!candidate.startsWith(root) || !Objects.equals(candidate.getParent(), root)) {
            throw new SecretResolutionException(reference, "Resolved secret path escapes secret store directory");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretResolutionException(reference, "Secret file not found");
        }
        try {
            new PrivateFileVault(privateStorages).requireRegularNonLink(candidate);
        } catch (UnsafeStorageException ex) {
            if (ex.reasonKind() == UnsafeStorageException.Reason.LINK_OR_REPARSE) {
                throw new SecretResolutionException(reference, "Symbolic links and NTFS junctions are not permitted in the secret store", ex);
            }
            throw new SecretResolutionException(reference, "Secret entry is not a regular file", ex);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Secret entry is not a regular file", ex);
        }
        verifyOwnerOnlyFile(root, candidate, reference);

        String raw = readBoundedUtf8(candidate, reference);
        String stripped = stripTrailingLineEnding(raw);
        if (stripped.isEmpty()) {
            throw new SecretResolutionException(reference, "Secret file is empty");
        }
        return SecretValue.of(stripped);
    }

    private void verifyOwnerOnlyDirectory(Path dir, SecretReference reference) {
        try {
            privateStorages.ruleFor(dir);
            PosixFileAttributeView posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                Set<PosixFilePermission> perms = posix.readAttributes().permissions();
                if (!Collections.disjoint(perms, GROUP_AND_OTHERS)) {
                    throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only");
                }
                return;
            }
            AclFileAttributeView aclView = Files.getFileAttributeView(dir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (aclView == null) {
                throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only");
            }
            verifyOwnerOnlyAcl(aclView.getOwner(), aclView.getAcl(), reference);
        } catch (UnsafeStorageException | IOException ex) {
            throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only", ex);
        }
    }

    private static void verifyOwnerOnlyAcl(UserPrincipal owner, List<AclEntry> entries, SecretReference reference) {
        if (entries == null || entries.isEmpty()) {
            throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only");
        }
        boolean hasOwnerAllow = false;
        for (AclEntry entry : entries) {
            if (entry.type() == AclEntryType.ALLOW) {
                if (!entry.principal().equals(owner)) {
                    throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only");
                }
                hasOwnerAllow = true;
            }
        }
        if (!hasOwnerAllow) {
            throw new SecretResolutionException(reference, "Secret store directory permissions must be owner-only");
        }
    }

    private void verifyOwnerOnlyFile(Path root, Path candidate, SecretReference reference) {
        try {
            privateStorages.requireOwnerOnlyFile(candidate);
            UserPrincipal dirOwner = Files.getOwner(root, LinkOption.NOFOLLOW_LINKS);
            UserPrincipal fileOwner = Files.getOwner(candidate, LinkOption.NOFOLLOW_LINKS);
            if (!Objects.equals(dirOwner, fileOwner)) {
                throw new SecretResolutionException(reference, "Secret file owner does not match secret store directory owner");
            }
        } catch (UnsafeStorageException | IOException ex) {
            throw new SecretResolutionException(reference, "Secret file permissions must be owner-only", ex);
        }
    }

    private static String readBoundedUtf8(Path candidate, SecretReference reference) {
        byte[] transfer = new byte[Math.min(4096, MAX_SECRET_BYTES)];
        byte[] raw = null;
        CharBuffer decoded = null;
        try (FileChannel channel = FileChannel.open(candidate, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > MAX_SECRET_BYTES) {
                throw new SecretResolutionException(reference, "Secret file exceeds maximum size of " + MAX_SECRET_BYTES + " bytes");
            }
            raw = new byte[(int) Math.min(channel.size(), MAX_SECRET_BYTES)];
            ByteBuffer buf = ByteBuffer.wrap(transfer);
            int total = 0;
            while (true) {
                buf.clear();
                int n = channel.read(buf);
                if (n < 0) {
                    break;
                }
                if (total + n > MAX_SECRET_BYTES) {
                    throw new SecretResolutionException(reference, "Secret file exceeds maximum size of " + MAX_SECRET_BYTES + " bytes");
                }
                if (total + n > raw.length) {
                    int nextCap = Math.clamp(Math.max((long) total + n, raw.length * 2L), 256, MAX_SECRET_BYTES);
                    byte[] grown = new byte[nextCap];
                    System.arraycopy(raw, 0, grown, 0, total);
                    Arrays.fill(raw, (byte) 0);
                    raw = grown;
                }
                System.arraycopy(transfer, 0, raw, total, n);
                total += n;
            }
            decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw, 0, total));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new SecretResolutionException(reference, "Secret file is not valid UTF-8", ex);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Failed to read secret file (" + ex.getClass().getSimpleName() + ")", ex);
        } finally {
            Arrays.fill(transfer, (byte) 0);
            if (raw != null) {
                Arrays.fill(raw, (byte) 0);
            }
            if (decoded != null && decoded.hasArray()) {
                Arrays.fill(decoded.array(), '\0');
            }
        }
    }

    private static String stripTrailingLineEnding(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return text.substring(0, end);
    }
}
