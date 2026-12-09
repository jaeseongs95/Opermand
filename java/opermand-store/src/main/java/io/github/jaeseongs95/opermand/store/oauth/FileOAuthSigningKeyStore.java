package io.github.jaeseongs95.opermand.store.oauth;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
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
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthSigningKeyStore;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;

/**
 * Cross-platform file-backed Ed25519 signing key store using {@link PrivateStorages} (POSIX 0700/0600 or Windows NTFS owner ACL).
 * Rejects UNC/device paths, symlinks, and NTFS junctions/reparse points, and zeroizes raw private key byte arrays after loading/saving.
 */
@Component
public final class FileOAuthSigningKeyStore implements OAuthSigningKeyStore {

    private static final String KEY_EXTENSION = ".ed25519";
    private static final byte[] ED25519_X509_PREFIX = new byte[] {
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };
    private static final Base64.Encoder B64_STD = Base64.getEncoder();
    private static final Base64.Decoder B64_STD_DEC = Base64.getDecoder();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final PrivateStorages privateStorages;

    public FileOAuthSigningKeyStore(PrivateStorages privateStorages) {
        this.privateStorages = Objects.requireNonNull(privateStorages, "privateStorages");
    }

    @Override
    public void ensureSafeDirectory(Path directory) {
        Objects.requireNonNull(directory, "directory");
        requireLocalPath(directory);
        Path absolute = directory.toAbsolutePath().normalize();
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
                String fileName = entry.getFileName().toString();
                if (!fileName.endsWith(KEY_EXTENSION)) {
                    continue;
                }
                String kidRaw = fileName.substring(0, fileName.length() - KEY_EXTENSION.length());
                OAuthKeyId keyId = new OAuthKeyId(kidRaw);
                Path candidate = realDir.resolve(fileName).normalize();
                if (!candidate.getParent().equals(realDir)) {
                    throw new UnsafeStorageException(candidate.toString(), "key file escaped key directory");
                }
                requireNoLinkOrReparse(candidate);
                privateStorages.requireOwnerOnlyFile(candidate);
                LoadedSigningKey loaded = readKeyFile(candidate, keyId);
                keys.put(keyId.value(), loaded);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load OAuth signing keys", e);
        }
        return Collections.unmodifiableMap(keys);
    }

    @Override
    public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) {
        Objects.requireNonNull(keyId, "keyId");
        ensureSafeDirectory(directory);
        Path realDir = directory.toAbsolutePath().normalize();
        Path target = realDir.resolve(keyId.value() + KEY_EXTENSION).normalize();
        if (!target.getParent().equals(realDir)) {
            throw new UnsafeStorageException(target.toString(), "key file escaped key directory");
        }
        byte[] pkcs8 = null;
        byte[] x509 = null;
        byte[] payload = null;
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair pair = kpg.generateKeyPair();
            pkcs8 = pair.getPrivate().getEncoded();
            x509 = pair.getPublic().getEncoded();
            String rawPubB64Url = extractRawEd25519PublicKeyBase64Url(x509);
            String encoded = B64_STD.encodeToString(pkcs8) + "\n" + B64_STD.encodeToString(x509) + "\n";
            payload = encoded.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = privateStorages.open(target, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            requireNoLinkOrReparse(target);
            privateStorages.requireOwnerOnlyFile(target);
            return new LoadedSigningKey(keyId, pair.getPrivate(), pair.getPublic(), rawPubB64Url);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save OAuth signing key " + keyId.value(), e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to generate Ed25519 OAuth signing key", e);
        } finally {
            zeroize(pkcs8);
            zeroize(x509);
            zeroize(payload);
        }
    }

    @Override
    public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(keyId, "keyId");
        requireLocalPath(directory);
        Path realDir = directory.toAbsolutePath().normalize();
        Path target = realDir.resolve(keyId.value() + KEY_EXTENSION).normalize();
        if (!target.getParent().equals(realDir)) {
            throw new UnsafeStorageException(target.toString(), "key file escaped key directory");
        }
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
        byte[] pkcs8 = null;
        byte[] x509 = null;
        try {
            rawFile = Files.readAllBytes(file);
            String content = new String(rawFile, StandardCharsets.UTF_8).trim();
            String[] lines = content.split("\\R");
            if (lines.length != 2) {
                throw new UnsafeStorageException(file.toString(), "corrupted Ed25519 key file format");
            }
            pkcs8 = B64_STD_DEC.decode(lines[0].trim());
            x509 = B64_STD_DEC.decode(lines[1].trim());
            KeyFactory kf = KeyFactory.getInstance("Ed25519");
            PrivateKey privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey publicKey = kf.generatePublic(new X509EncodedKeySpec(x509));
            String rawPubB64Url = extractRawEd25519PublicKeyBase64Url(x509);
            return new LoadedSigningKey(keyId, privateKey, publicKey, rawPubB64Url);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new UnsafeStorageException(file.toString(), "invalid Ed25519 key material: " + e.getMessage(), e);
        } finally {
            zeroize(rawFile);
            zeroize(pkcs8);
            zeroize(x509);
        }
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

    private static void requireLocalPath(Path path) {
        String raw = path.toString();
        if (raw.startsWith("\\\\") || raw.startsWith("//") || raw.startsWith("\\/") || raw.startsWith("/\\")
            || raw.startsWith("\\\\?\\") || raw.startsWith("\\\\.\\")) {
            throw new UnsafeStorageException(raw, "UNC or device path is forbidden for OAuth signing key directory");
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
