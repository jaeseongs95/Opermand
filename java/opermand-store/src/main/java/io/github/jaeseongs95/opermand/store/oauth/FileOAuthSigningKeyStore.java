package io.github.jaeseongs95.opermand.store.oauth;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthSigningKeyStore;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Cross-platform file-backed Ed25519 signing key store using {@link PrivateStorages} (POSIX 0700/0600 or Windows NTFS owner ACL).
 * Rejects UNC/device paths, symlinks, and NTFS junctions/reparse points, opens key files with {@link LinkOption#NOFOLLOW_LINKS},
 * and keeps private key material strictly in zeroized {@code byte[]} buffers without immutable {@link String} copies.
 */
@Component
public final class FileOAuthSigningKeyStore implements OAuthSigningKeyStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileOAuthSigningKeyStore.class);
    private static final String KEY_EXTENSION = ".ed25519";
    private static final String TEMP_EXTENSION = ".key";
    private static final String CORRUPTED_KEY_FORMAT = "corrupted Ed25519 key file format";
    private static final String ED25519_ALGORITHM = "Ed25519";
    private static final int MAX_KEY_FILE_BYTES = 16_384;
    private static final byte[] ED25519_X509_PREFIX = new byte[] {
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };
    private static final Base64.Encoder B64_STD = Base64.getEncoder();
    private static final Base64.Decoder B64_STD_DEC = Base64.getDecoder();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final PrivateStorages privateStorages;
    private final SecureRandom tempNameRandom = new SecureRandom();

    public FileOAuthSigningKeyStore(PrivateStorages privateStorages) {
        this.privateStorages = Objects.requireNonNull(privateStorages, "privateStorages");
    }

    @Override
    public void ensureSafeDirectory(Path directory) {
        Objects.requireNonNull(directory, "directory");
        PrivateFileVault.requireLocalPath(directory);
        Path absolute = directory.toAbsolutePath().normalize();
        PrivateFileVault.requireLocalPath(absolute);
        requireNoLinkOrReparseInChain(absolute);
        try {
            if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                privateStorages.createFolder(absolute);
            }
            requireNoLinkOrReparseInChain(absolute);
            Path realDir = absolute.toRealPath();
            if (!realDir.equals(absolute)) {
                throw new UnsafeStorageException(absolute.toString(), "key directory resolved through a link or reparse point");
            }
            privateStorages.requireOwnerOnlyDirectory(realDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare OAuth signing key directory", e);
        }
    }

    @Override
    public Map<String, LoadedSigningKey> loadAllKeys(Path directory) {
        ensureSafeDirectory(directory);
        Path realDir = directory.toAbsolutePath().normalize();
        Map<String, LoadedSigningKey> keys = new LinkedHashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(realDir, "*" + KEY_EXTENSION)) {
            for (Path entry : stream) {
                loadKeyEntry(realDir, entry, keys);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load OAuth signing keys", e);
        }
        return Collections.unmodifiableMap(keys);
    }

    private void loadKeyEntry(Path realDir, Path entry, Map<String, LoadedSigningKey> keys) throws IOException {
        String fileName = entry.getFileName().toString();
        if (!fileName.endsWith(KEY_EXTENSION)) {
            return;
        }
        String kidRaw = fileName.substring(0, fileName.length() - KEY_EXTENSION.length());
        OAuthKeyId keyId = new OAuthKeyId(kidRaw);
        Path candidate = resolveInsideDirectory(realDir, fileName);
        requireNoLinkOrReparse(candidate);
        privateStorages.requireOwnerOnlyFile(candidate);
        LoadedSigningKey loaded = readKeyFile(candidate, keyId);
        keys.put(keyId.value(), loaded);
    }

    @Override
    public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) {
        Objects.requireNonNull(keyId, "keyId");
        ensureSafeDirectory(directory);
        Path realDir = directory.toAbsolutePath().normalize();
        Path target = resolveInsideDirectory(realDir, keyId.value() + KEY_EXTENSION);
        Path temp = resolveInsideDirectory(realDir, ".tmp-" + keyId.value() + "-" + randomHex16() + TEMP_EXTENSION);
        byte[] pkcs8 = null;
        byte[] x509 = null;
        byte[] pkcs8B64 = null;
        byte[] x509B64 = null;
        byte[] payload = null;
        boolean moved = false;
        boolean completed = false;
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(ED25519_ALGORITHM);
            KeyPair pair = kpg.generateKeyPair();
            pkcs8 = pair.getPrivate().getEncoded();
            x509 = pair.getPublic().getEncoded();
            String rawPubB64Url = extractRawEd25519PublicKeyBase64Url(x509);
            pkcs8B64 = B64_STD.encode(pkcs8);
            x509B64 = B64_STD.encode(x509);
            payload = new byte[pkcs8B64.length + 1 + x509B64.length + 1];
            System.arraycopy(pkcs8B64, 0, payload, 0, pkcs8B64.length);
            payload[pkcs8B64.length] = '\n';
            System.arraycopy(x509B64, 0, payload, pkcs8B64.length + 1, x509B64.length);
            payload[payload.length - 1] = '\n';
            try (FileChannel channel = privateStorages.open(temp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            requireNoLinkOrReparse(temp);
            privateStorages.requireOwnerOnlyFile(temp);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            Files.move(temp, target);
            moved = true;
            requireNoLinkOrReparse(target);
            privateStorages.requireOwnerOnlyFile(target);
            completed = true;
            return new LoadedSigningKey(keyId, pair.getPrivate(), pair.getPublic(), rawPubB64Url);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save OAuth signing key " + keyId.value(), e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to generate Ed25519 OAuth signing key", e);
        } finally {
            if (!completed) {
                if (!moved) {
                    deleteQuietly(temp);
                } else {
                    deleteQuietly(target);
                }
            }
            zeroize(pkcs8);
            zeroize(x509);
            zeroize(pkcs8B64);
            zeroize(x509B64);
            zeroize(payload);
        }
    }

    @Override
    public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(keyId, "keyId");
        PrivateFileVault.requireLocalPath(directory);
        Path realDir = directory.toAbsolutePath().normalize();
        PrivateFileVault.requireLocalPath(realDir);
        requireNoLinkOrReparseInChain(realDir);
        Path target = resolveInsideDirectory(realDir, keyId.value() + KEY_EXTENSION);
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                requireNoLinkOrReparse(target);
                Files.deleteIfExists(target);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete retired OAuth signing key " + keyId.value(), e);
        }
    }

    private static LoadedSigningKey readKeyFile(Path file, OAuthKeyId keyId) throws IOException {
        byte[] rawFile = null;
        byte[] line0 = null;
        byte[] line1 = null;
        byte[] pkcs8 = null;
        byte[] x509 = null;
        try {
            rawFile = readRegularFileNoFollow(file);
            byte[][] lines = splitTwoLines(rawFile, file);
            line0 = lines[0];
            line1 = lines[1];
            pkcs8 = B64_STD_DEC.decode(line0);
            x509 = B64_STD_DEC.decode(line1);
            KeyFactory kf = KeyFactory.getInstance(ED25519_ALGORITHM);
            PrivateKey privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey publicKey = kf.generatePublic(new X509EncodedKeySpec(x509));
            String rawPubB64Url = extractRawEd25519PublicKeyBase64Url(x509);
            return new LoadedSigningKey(keyId, privateKey, publicKey, rawPubB64Url);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new UnsafeStorageException(file.toString(), "invalid Ed25519 key material: " + e.getMessage(), e);
        } finally {
            zeroize(rawFile);
            zeroize(line0);
            zeroize(line1);
            zeroize(pkcs8);
            zeroize(x509);
        }
    }

    private static byte[] readRegularFileNoFollow(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            long size = channel.size();
            if (size <= 0 || size > MAX_KEY_FILE_BYTES) {
                throw new UnsafeStorageException(file.toString(), "unexpected Ed25519 key file size: " + size);
            }
            byte[] buf = new byte[(int) size];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            while (bb.hasRemaining()) {
                int read = channel.read(bb);
                if (read < 0) {
                    break;
                }
            }
            if (bb.hasRemaining()) {
                byte[] exact = Arrays.copyOf(buf, bb.position());
                zeroize(buf);
                return exact;
            }
            return buf;
        }
    }

    private static byte[][] splitTwoLines(byte[] raw, Path file) {
        int start = skipWhitespaceForward(raw, 0, raw.length);
        int end = skipWhitespaceBackward(raw, start, raw.length);
        int newline = findNewline(raw, start, end);
        if (newline < 0) {
            throw new UnsafeStorageException(file.toString(), CORRUPTED_KEY_FORMAT);
        }
        int line0End = skipWhitespaceBackward(raw, start, newline);
        int line1Start = skipWhitespaceForward(raw, newline + 1, end);
        if (findNewline(raw, line1Start, end) >= 0 || line0End <= start || end <= line1Start) {
            throw new UnsafeStorageException(file.toString(), CORRUPTED_KEY_FORMAT);
        }
        return new byte[][] {
            Arrays.copyOfRange(raw, start, line0End),
            Arrays.copyOfRange(raw, line1Start, end)
        };
    }

    private static int skipWhitespaceForward(byte[] raw, int from, int to) {
        int i = from;
        while (i < to && isWhitespace(raw[i])) {
            i++;
        }
        return i;
    }

    private static int skipWhitespaceBackward(byte[] raw, int from, int to) {
        int i = to;
        while (i > from && isWhitespace(raw[i - 1])) {
            i--;
        }
        return i;
    }

    private static int findNewline(byte[] raw, int from, int to) {
        for (int i = from; i < to; i++) {
            if (raw[i] == '\n' || raw[i] == '\r') {
                return i;
            }
        }
        return -1;
    }

    private static boolean isWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r';
    }

    private static Path resolveInsideDirectory(Path realDir, String fileName) {
        Path target = realDir.resolve(fileName).normalize();
        if (!realDir.equals(target.getParent())) {
            throw new UnsafeStorageException(target.toString(), "key file escaped key directory");
        }
        return target;
    }

    public static String extractRawEd25519PublicKeyBase64Url(byte[] x509Spki) {
        if (x509Spki == null || x509Spki.length != ED25519_X509_PREFIX.length + 32) {
            throw new IllegalArgumentException("Unexpected Ed25519 X.509 public key length");
        }
        for (int i = 0; i < ED25519_X509_PREFIX.length; i++) {
            if (x509Spki[i] != ED25519_X509_PREFIX[i]) {
                throw new IllegalArgumentException("Unexpected Ed25519 X.509 SPKI header");
            }
        }
        byte[] raw32 = Arrays.copyOfRange(x509Spki, ED25519_X509_PREFIX.length, x509Spki.length);
        return B64_URL.encodeToString(raw32);
    }

    private String randomHex16() {
        byte[] bytes = new byte[8];
        tempNameRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            LOG.debug("Best-effort OAuth signing key temp cleanup failed: {}", file.getFileName(), ex);
        }
    }

    private static void requireNoLinkOrReparseInChain(Path absoluteNormalized) {
        Path root = absoluteNormalized.getRoot();
        if (root == null) {
            return;
        }
        Path cursor = root;
        for (Path part : absoluteNormalized) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                requireNoLinkOrReparse(cursor);
            }
        }
    }

    private static void requireNoLinkOrReparse(Path path) {
        if (Files.isSymbolicLink(path)) {
            throw new UnsafeStorageException(path.toString(), "symbolic link is forbidden in OAuth signing key path");
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new UnsafeStorageException(path.toString(), "reparse point or special file is forbidden in OAuth signing key path");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to inspect OAuth key path attributes", e);
        }
    }

    private static void zeroize(byte[] bytes) {
        if (bytes != null) {
            Arrays.fill(bytes, (byte) 0);
        }
    }
}
