package io.github.jaeseongs95.opermand.store.target;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.app.target.TargetSecretKind;
import io.github.jaeseongs95.opermand.app.target.TargetSecretStore;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * File-backed AES-256-GCM vault for write-only SSH secrets entered via the Admin Console.
 * Uses {@link AttachmentKeyring} for key management and {@link PrivateStorages} for strict owner-only permissions
 * and symlink refusal without storing secrets in database columns.
 */
@Repository
public class FileTargetSecretStore implements TargetSecretStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileTargetSecretStore.class);
    private static final byte[] MAGIC = {'T', 'S', '1', 0};
    private static final byte VERSION = 1;
    private static final int IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final int SECRET_ID_BYTES = 24;
    static final int MAX_ENVELOPE_BYTES = 64 * 1024;
    private static final Pattern HEX_48 = Pattern.compile("[0-9a-f]{48}");
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    /** Seam for deterministic testing of atomic-move fallback behavior. */
    @FunctionalInterface
    interface FileMover {
        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    private final Path rootFolder;
    private final AttachmentKeyring keyring;
    private final PrivateStorages storages;
    private final SecureRandom random;
    private final FileMover fileMover;

    @Autowired
    public FileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random
    ) {
        this(roots, keyring, storages, random, Files::move);
    }

    FileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random,
        FileMover fileMover
    ) {
        Path rawRoot = Objects.requireNonNull(roots, "roots").targetSecrets();
        PrivateFileVault.requireLocalPath(rawRoot);
        this.rootFolder = rawRoot.toAbsolutePath().normalize();
        PrivateFileVault.requireLocalPath(this.rootFolder);
        this.keyring = Objects.requireNonNull(keyring, "keyring");
        this.storages = Objects.requireNonNull(storages, "storages");
        this.random = Objects.requireNonNull(random, "random");
        this.fileMover = Objects.requireNonNull(fileMover, "fileMover");
    }

    @Override
    public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(secret, "secret");

        byte[] idBytes = new byte[SECRET_ID_BYTES];
        random.nextBytes(idBytes);
        String secretId = HexFormat.of().formatHex(idBytes);

        char[] chars = secret.reveal();
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        byte[] plaintext = new byte[encoded.remaining()];
        encoded.get(plaintext);
        Arrays.fill(chars, '\0');
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), (byte) 0);
        }
        try {
            byte[] envelope = encrypt(secretId, alias, kind, plaintext);
            if (envelope.length > MAX_ENVELOPE_BYTES) {
                throw new IllegalArgumentException("Encrypted target secret exceeds maximum size of " + MAX_ENVELOPE_BYTES + " bytes");
            }
            writeEnvelope(secretId, envelope);
            return secretId;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    @Override
    public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(kind, "kind");
        if (secretId == null || !HEX_48.matcher(secretId).matches()) {
            return new SecretResolution.Missing();
        }
        Path file = rootFolder.resolve(secretId + ".enc");
        try {
            Path realRoot = verifySafeExistingRoot(rootFolder);
            if (realRoot == null) {
                return new SecretResolution.Missing();
            }
            if (!isSafeRegularSecretFile(realRoot, file)) {
                return new SecretResolution.Missing();
            }
            storages.requireOwnerOnlyFile(file);
            byte[] envelope = readBoundedNoFollow(file);
            byte[] plaintext = decrypt(secretId, alias, kind, envelope);
            if (plaintext == null || plaintext.length == 0) {
                return new SecretResolution.Missing();
            }
            try {
                return new SecretResolution.Found(SecretValue.of(new String(plaintext, StandardCharsets.UTF_8)));
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (IOException | UncheckedIOException | UnsafeStorageException | IllegalStateException ex) {
            LOG.warn("Unable to read stored {} secret for profile {}", kind, alias.value(), ex);
            return new SecretResolution.Missing();
        }
    }

    @Override
    public void deleteIfExists(String secretId) {
        if (secretId == null || !HEX_48.matcher(secretId).matches()) {
            return;
        }
        Path file = rootFolder.resolve(secretId + ".enc");
        try {
            Path realRoot = verifySafeExistingRoot(rootFolder);
            if (realRoot != null && isSafeRegularSecretFile(realRoot, file)) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ex) {
            LOG.debug("Best-effort secret blob delete failed for secretId {}", secretId, ex);
        }
    }

    private byte[] encrypt(String secretId, ProfileAlias alias, TargetSecretKind kind, byte[] plaintext) {
        AttachmentKeyring.KeyEntry active = keyring.activeKey();
        byte[] keyIdBytes = active.keyId().getBytes(StandardCharsets.UTF_8);
        if (keyIdBytes.length == 0 || keyIdBytes.length > 255) {
            throw new IllegalStateException("Key id length out of range: " + keyIdBytes.length);
        }
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        byte[] aad = aad(secretId, alias, kind);
        byte[] sealed;
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, active.secretKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad);
            sealed = cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt target secret", e);
        }
        int headerLen = MAGIC.length + 1 + 1 + keyIdBytes.length + IV_BYTES;
        byte[] out = new byte[headerLen + sealed.length];
        int pos = 0;
        System.arraycopy(MAGIC, 0, out, pos, MAGIC.length);
        pos += MAGIC.length;
        out[pos++] = VERSION;
        out[pos++] = (byte) keyIdBytes.length;
        System.arraycopy(keyIdBytes, 0, out, pos, keyIdBytes.length);
        pos += keyIdBytes.length;
        System.arraycopy(iv, 0, out, pos, IV_BYTES);
        pos += IV_BYTES;
        System.arraycopy(sealed, 0, out, pos, sealed.length);
        return out;
    }

    private byte[] decrypt(String secretId, ProfileAlias alias, TargetSecretKind kind, byte[] envelope) {
        int minHeader = MAGIC.length + 1 + 1 + 1 + IV_BYTES + GCM_TAG_BYTES;
        if (envelope.length < minHeader) {
            return null;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (envelope[i] != MAGIC[i]) {
                return null;
            }
        }
        if (envelope[4] != VERSION) {
            return null;
        }
        int keyIdLen = Byte.toUnsignedInt(envelope[5]);
        int ivOffset = 6 + keyIdLen;
        if (keyIdLen == 0 || envelope.length < ivOffset + IV_BYTES + GCM_TAG_BYTES) {
            return null;
        }
        String keyId = new String(envelope, 6, keyIdLen, StandardCharsets.UTF_8);
        SecretKey key = keyring.findKey(keyId).orElse(null);
        if (key == null) {
            return null;
        }
        byte[] iv = Arrays.copyOfRange(envelope, ivOffset, ivOffset + IV_BYTES);
        int cipherOffset = ivOffset + IV_BYTES;
        byte[] ciphertext = Arrays.copyOfRange(envelope, cipherOffset, envelope.length);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad(secretId, alias, kind));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private void writeEnvelope(String secretId, byte[] envelope) {
        Path tmp = null;
        Throwable primary = null;
        try {
            rejectReparsePointChain(rootFolder);
            storages.createFolder(rootFolder);
            Path realRoot = verifySafeExistingRoot(rootFolder);
            if (realRoot == null) {
                throw new IOException("Target secrets folder is not a regular directory");
            }
            byte[] suffix = new byte[8];
            random.nextBytes(suffix);
            tmp = rootFolder.resolve(".tmp-" + HexFormat.of().formatHex(suffix));
            try (FileChannel ch = storages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer buf = ByteBuffer.wrap(envelope);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Path dest = rootFolder.resolve(secretId + ".enc");
            rejectReparsePointIfPresent(dest);
            moveReplacingAtomically(tmp, dest);
            tmp = null;
        } catch (IOException ex) {
            UncheckedIOException wrapped = new UncheckedIOException("Failed to write encrypted target secret", ex);
            primary = wrapped;
            throw wrapped;
        } catch (RuntimeException | Error ex) {
            primary = ex;
            throw ex;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanupEx) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupEx);
                    }
                    LOG.debug("Best-effort temp secret cleanup failed for {}", tmp.getFileName(), cleanupEx);
                }
            }
        }
    }

    /**
     * Walks every existing path segment from the filesystem root to {@code target}, rejecting any symbolic link or
     * Windows NTFS reparse point/junction ({@link BasicFileAttributes#isOther()}).
     */
    private static void rejectReparsePointChain(Path target) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Path cursor = normalized.getRoot();
        for (Path segment : normalized) {
            cursor = cursor == null ? segment : cursor.resolve(segment);
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                break;
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new IOException("Symlink or reparse point rejected in path chain: " + cursor);
            }
        }
    }

    /**
     * Verifies {@code root} exists as a real non-reparse directory with no symlink or NTFS junction anywhere in its
     * ancestor hierarchy, returning its canonical real path or {@code null} when missing.
     */
    private static Path verifySafeExistingRoot(Path root) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isDirectory()) {
            throw new IOException("Target secrets root is not a regular non-reparse directory: " + root);
        }
        rejectReparsePointChain(root);
        Path noFollowReal = root.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path followedReal = root.toRealPath();
        if (!noFollowReal.equals(followedReal)) {
            throw new IOException("Target secrets root contains redirected ancestor link or junction: " + root);
        }
        return followedReal;
    }

    private static boolean isSafeRegularSecretFile(Path realRoot, Path file) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return false;
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
            return false;
        }
        Path realFile = file.toRealPath(LinkOption.NOFOLLOW_LINKS);
        return realRoot.equals(realFile.getParent()) && realFile.equals(file.toRealPath());
    }

    private static void rejectReparsePointIfPresent(Path file) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return;
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
            throw new IOException("Refusing to overwrite symlink, reparse point, or non-regular file: " + file);
        }
    }

    private static byte[] readBoundedNoFollow(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_ENVELOPE_BYTES + 1);
            if (bytes.length > MAX_ENVELOPE_BYTES) {
                throw new IOException("Encrypted target secret exceeds maximum size of " + MAX_ENVELOPE_BYTES + " bytes");
            }
            return bytes;
        }
    }

    private void moveReplacingAtomically(Path source, Path target) throws IOException {
        try {
            fileMover.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            LOG.debug("Atomic move unsupported for target secret vault; falling back to replace move", ex);
            fileMover.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] aad(String secretId, ProfileAlias alias, TargetSecretKind kind) {
        return ("opermand-target-secret:v1:" + secretId + ":" + alias.value() + ":" + kind.name()).getBytes(StandardCharsets.UTF_8);
    }
}
