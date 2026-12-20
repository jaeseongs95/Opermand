package io.github.jaeseongs95.opermand.store.target;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    /** Seam for deterministic testing of secret deletion I/O failures. */
    @FunctionalInterface
    interface FileDeleter {
        boolean deleteIfExists(Path target) throws IOException;
    }

    private final Path rootFolder;
    private final AttachmentKeyring keyring;
    private final PrivateStorages storages;
    private final PrivateFileVault vault;
    private final SecureRandom random;
    private final FileDeleter fileDeleter;

    public FileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random
    ) {
        this(roots, keyring, storages, random, Files::move, Files::deleteIfExists);
    }

    FileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random,
        FileMover fileMover
    ) {
        this(roots, keyring, storages, random, fileMover, Files::deleteIfExists);
    }

    FileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random,
        FileMover fileMover,
        FileDeleter fileDeleter
    ) {
        Path rawRoot = Objects.requireNonNull(roots, "roots").targetSecrets();
        PrivateFileVault.requireLocalPath(rawRoot);
        this.rootFolder = rawRoot.toAbsolutePath();
        PrivateFileVault.requireLocalPath(this.rootFolder);
        PrivateFileVault.requireLocalPath(this.rootFolder.normalize());
        this.keyring = Objects.requireNonNull(keyring, "keyring");
        this.storages = Objects.requireNonNull(storages, "storages");
        this.random = Objects.requireNonNull(random, "random");
        FileMover mover = Objects.requireNonNull(fileMover, "fileMover");
        this.fileDeleter = Objects.requireNonNull(fileDeleter, "fileDeleter");
        this.vault = new PrivateFileVault(this.storages, mover::move);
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
        try {
            Path realRoot = PrivateFileVault.verifySafeExistingDirectory(rootFolder);
            if (realRoot == null) {
                return new SecretResolution.Missing();
            }
            Path file = realRoot.resolve(secretId + ".enc");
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
        try {
            Path realRoot = PrivateFileVault.verifySafeExistingDirectory(rootFolder);
            if (realRoot == null) {
                return;
            }
            Path file = realRoot.resolve(secretId + ".enc");
            if (isSafeRegularSecretFile(realRoot, file)) {
                fileDeleter.deleteIfExists(file);
            } else if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                LOG.warn("Refusing to delete non-regular or symlinked target secret entry for secretId {}", secretId);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to delete target secret blob for secretId " + secretId, ex);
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
        } catch (AEADBadTagException e) {
            LOG.warn("Target secret authentication failed (tampered payload or mismatched binding) for profile {} ({})",
                alias.value(), kind, e);
            return null;
        } catch (GeneralSecurityException e) {
            LOG.error("Cryptographic failure while decrypting target secret for profile {} ({})",
                alias.value(), kind, e);
            return null;
        }
    }

    private void writeEnvelope(String secretId, byte[] envelope) {
        Path tmp = null;
        Throwable primary = null;
        try {
            vault.createPrivateFolderIo(rootFolder);
            Path realRoot;
            try {
                realRoot = PrivateFileVault.verifySafeExistingDirectory(rootFolder);
            } catch (UnsafeStorageException ex) {
                throw new IOException(ex.getMessage(), ex);
            }
            if (realRoot == null) {
                throw new IOException("Target secrets folder is not a regular directory");
            }
            byte[] suffix = new byte[8];
            random.nextBytes(suffix);
            tmp = realRoot.resolve(".tmp-" + HexFormat.of().formatHex(suffix));
            try (FileChannel ch = storages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer buf = ByteBuffer.wrap(envelope);
                while (buf.hasRemaining()) {
                    if (ch.write(buf) <= 0) {
                        throw new IOException("File channel write made no progress");
                    }
                }
                ch.force(true);
            }
            Path dest = realRoot.resolve(secretId + ".enc");
            rejectReparsePointIfPresent(dest);
            try {
                vault.moveReplacingWithSync(tmp, dest);
            } catch (UnsafeStorageException ex) {
                throw new IOException(ex.getMessage(), ex);
            }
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

    private static byte[] aad(String secretId, ProfileAlias alias, TargetSecretKind kind) {
        return ("opermand-target-secret:v1:" + secretId + ":" + alias.value() + ":" + kind.name()).getBytes(StandardCharsets.UTF_8);
    }
}
