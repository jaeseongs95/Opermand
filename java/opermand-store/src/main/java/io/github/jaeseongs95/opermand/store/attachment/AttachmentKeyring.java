package io.github.jaeseongs95.opermand.store.attachment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * File-backed AES-256 keyring for operation-body attachments (stage 4 design B-15).
 *
 * <p>Format: UTF-8 text file starting with {@code # PAT1-KEYRING v1}, followed by one line per key:
 * {@code <keyId> <ACTIVE|RETIRED> <createdAtIso> <base64-32-byte-key>}.
 *
 * <p>Invariants:
 * <ul>
 * <li>Created private to its owner via {@link PrivateStorages}, written to a temp file + {@code force(true)} + {@code REPLACE_EXISTING} move (no {@code ATOMIC_MOVE}).</li>
 *   <li>Exactly one key is {@code ACTIVE} at any time; key rotation demotes the previous active key to {@code RETIRED} and retains it permanently so history remains decryptable forever (C2-1).</li>
 * </ul>
 */
public class AttachmentKeyring {

    public static final String DEFAULT_FILE_NAME = "attachment.keys";
    private static final String HEADER = "# PAT1-KEYRING v1";
    private static final int KEY_BYTES = 32;
    private static final int KEY_ID_RANDOM_BYTES = 8;
    private static final int MAX_KEYRING_BYTES = 1024 * 1024;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final int JVM_LOCK_STRIPES = 64;
    private static final ReentrantLock[] JVM_FILE_LOCKS = createLockStripes();

    private static ReentrantLock[] createLockStripes() {
        ReentrantLock[] stripes = new ReentrantLock[JVM_LOCK_STRIPES];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
        return stripes;
    }

    private static ReentrantLock jvmLockFor(Path lockFile) {
        int stripe = Math.floorMod(lockFile.toAbsolutePath().normalize().hashCode(), JVM_LOCK_STRIPES);
        return JVM_FILE_LOCKS[stripe];
    }

    @FunctionalInterface
    private interface LockedAction<T> {
        T run();
    }

    private final Path keyFile;
    private final PrivateStorages storages;
    private final PrivateFileVault vault;
    private final SecureRandom random;
    private final Clock clock;

    private final Map<String, KeyRecord> keys = new LinkedHashMap<>();
    private KeyRecord active;
    private boolean loaded;

    public AttachmentKeyring(StorageRoots roots, PrivateStorages storages, SecureRandom random, Clock clock, ObjectProvider<AttachmentKeyLocation> overrideLocation) {
        this(resolvePath(roots, overrideLocation), storages, random, clock);
    }

    public AttachmentKeyring(Path keyFile, PrivateStorages storages, SecureRandom random, Clock clock) {
        this(keyFile, storages, new PrivateFileVault(storages), random, clock);
    }

    AttachmentKeyring(Path keyFile, PrivateStorages storages, PrivateFileVault vault, SecureRandom random, Clock clock) {
        Objects.requireNonNull(keyFile, "keyFile");
        PrivateFileVault.requireLocalPath(keyFile);
        this.keyFile = keyFile.toAbsolutePath();
        PrivateFileVault.requireLocalPath(this.keyFile);
        PrivateFileVault.requireLocalPath(this.keyFile.normalize());
        this.storages = Objects.requireNonNull(storages, "storages");
        this.vault = Objects.requireNonNull(vault, "vault");
        this.random = Objects.requireNonNull(random, "random");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private static Path resolvePath(StorageRoots roots, ObjectProvider<AttachmentKeyLocation> overrideLocation) {
        Objects.requireNonNull(roots, "roots");
        AttachmentKeyLocation override = overrideLocation == null ? null : overrideLocation.getIfAvailable();
        return override != null ? override.file() : roots.keyring().resolve(DEFAULT_FILE_NAME);
    }

    public Path keyFile() {
        return keyFile;
    }

    /** Returns the currently active AES-256 key, creating the keyring file on first use if it does not yet exist. */
    public synchronized KeyEntry activeKey() {
        ensureLoaded(true);
        return new KeyEntry(active.keyId(), active.secretKey());
    }

    /** Looks up an active or retired key by id. Reloads from disk once on a cache miss in case an external rotation occurred. */
    public synchronized Optional<SecretKey> findKey(String keyId) {
        Objects.requireNonNull(keyId, "keyId");
        ensureLoaded(false);
        KeyRecord found = keys.get(keyId);
        if (found != null) {
            return Optional.of(found.secretKey());
        }
        Path safeKeyFile = validateKeyFileChain();
        if (Files.exists(safeKeyFile, LinkOption.NOFOLLOW_LINKS)) {
            reloadFromDisk(safeKeyFile);
            found = keys.get(keyId);
            if (found != null) {
                return Optional.of(found.secretKey());
            }
        }
        return Optional.empty();
    }

    /** Rotates to a fresh active AES-256 key while permanently keeping all existing keys as {@code RETIRED}. */
    public synchronized KeyEntry rotate() {
        ensureLoaded(true);
        Path safeKeyFile = validateKeyFileChain();
        try {
            return withKeyringLock(safeKeyFile, () -> {
                if (Files.exists(safeKeyFile, LinkOption.NOFOLLOW_LINKS)) {
                    reloadFromDisk(safeKeyFile);
                }
                List<KeyRecord> updated = new ArrayList<>(keys.size() + 1);
                boolean applied = false;
                try {
                    for (KeyRecord existing : keys.values()) {
                        updated.add(existing.status() == KeyStatus.ACTIVE
                            ? new KeyRecord(existing.keyId(), KeyStatus.RETIRED, existing.createdAt(), existing.rawKey().clone())
                            : new KeyRecord(existing.keyId(), existing.status(), existing.createdAt(), existing.rawKey().clone()));
                    }
                    KeyRecord fresh = generateActive();
                    updated.add(fresh);
                    persist(safeKeyFile, updated, false);
                    applyLoaded(updated);
                    applied = true;
                    return new KeyEntry(fresh.keyId(), fresh.secretKey());
                } finally {
                    if (!applied) {
                        for (KeyRecord rec : updated) {
                            Arrays.fill(rec.rawKey(), (byte) 0);
                        }
                    }
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to rotate attachment keyring " + keyFile, e);
        }
    }

    private void ensureLoaded(boolean createIfMissing) {
        if (loaded) {
            return;
        }
        Path safeKeyFile = validateKeyFileChain();
        if (Files.exists(safeKeyFile, LinkOption.NOFOLLOW_LINKS)) {
            reloadFromDisk(safeKeyFile);
            return;
        }
        if (!createIfMissing) {
            return;
        }
        try {
            withKeyringLock(safeKeyFile, () -> {
                if (Files.exists(safeKeyFile, LinkOption.NOFOLLOW_LINKS)) {
                    reloadFromDisk(safeKeyFile);
                    return null;
                }
                KeyRecord initial = generateActive();
                try {
                    persist(safeKeyFile, List.of(initial), true);
                } catch (UncheckedIOException wrapped) {
                    if (wrapped.getCause() instanceof FileAlreadyExistsException) {
                        Arrays.fill(initial.rawKey(), (byte) 0);
                        reloadFromDisk(safeKeyFile);
                        return null;
                    }
                    Arrays.fill(initial.rawKey(), (byte) 0);
                    throw wrapped;
                }
                applyLoaded(List.of(initial));
                return null;
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to initialize attachment keyring " + keyFile, e);
        }
    }

    private <T> T withKeyringLock(Path safeKeyFile, LockedAction<T> action) throws IOException {
        Path parent = safeKeyFile.getParent() != null ? safeKeyFile.getParent() : Path.of(".").toAbsolutePath().normalize();
        Path lockFile = parent.resolve("." + safeKeyFile.getFileName().toString() + ".lock");
        ReentrantLock jvmLock = jvmLockFor(lockFile);
        jvmLock.lock();
        try {
            vault.ensureDirectory(parent);
            if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
                vault.requireRegularNonLink(lockFile);
            }
            try (FileChannel lockChannel = vault.openPrivate(parent, lockFile, Set.of(StandardOpenOption.WRITE), Set.of(StandardOpenOption.WRITE));
                 FileLock lock = lockChannel.lock()) {
                if (!lock.isValid()) {
                    throw new IOException("Failed to acquire valid lock on " + lockFile);
                }
                return action.run();
            }
        } finally {
            jvmLock.unlock();
        }
    }

    private Path validateKeyFileChain() {
        try {
            Path safeKeyFile = PrivateFileVault.validateNoLinkOrReparseInChain(keyFile);
            Path parent = safeKeyFile.getParent();
            if (parent != null) {
                vault.requireDirectoryNonLink(parent);
            }
            return safeKeyFile;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to inspect attachment keyring path " + keyFile, e);
        }
    }

    private void reloadFromDisk(Path safeKeyFile) {
        byte[] raw = null;
        try {
            Path parent = safeKeyFile.getParent();
            if (parent != null) {
                vault.requireDirectoryNonLink(parent);
            }
            vault.requireRegularNonLink(safeKeyFile);
            storages.requireOwnerOnlyFile(safeKeyFile);
            raw = vault.readBoundedRegularFile(safeKeyFile, MAX_KEYRING_BYTES);
            java.nio.CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw));
            try {
                List<String> lines = new ArrayList<>();
                int start = 0;
                for (int i = 0; i < decoded.length(); i++) {
                    char ch = decoded.charAt(i);
                    if (ch == '\n' || ch == '\r') {
                        lines.add(decoded.subSequence(start, i).toString());
                        if (ch == '\r' && i + 1 < decoded.length() && decoded.charAt(i + 1) == '\n') {
                            i++;
                        }
                        start = i + 1;
                    }
                }
                if (start < decoded.length()) {
                    lines.add(decoded.subSequence(start, decoded.length()).toString());
                }
                List<KeyRecord> parsed = parse(lines);
                applyLoaded(parsed);
            } finally {
                if (decoded.hasArray()) {
                    Arrays.fill(decoded.array(), '\0');
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read attachment keyring " + keyFile, e);
        } finally {
            if (raw != null) {
                Arrays.fill(raw, (byte) 0);
            }
        }
    }

    private List<KeyRecord> parse(List<String> lines) {
        List<KeyRecord> parsed = new ArrayList<>();
        boolean completed = false;
        try {
            boolean seenHeader = false;
            int activeCount = 0;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (!seenHeader && HEADER.equals(line)) {
                    seenHeader = true;
                    continue;
                }
                if (line.startsWith("#")) {
                    continue;
                }
                String[] parts = WHITESPACE.split(line);
                if (parts.length != 4) {
                    throw new IllegalStateException("Malformed attachment keyring entry in " + keyFile);
                }
                String id = parts[0];
                if (id.isEmpty() || id.getBytes(StandardCharsets.UTF_8).length > 255) {
                    throw new IllegalStateException("Invalid key id length in " + keyFile);
                }
                if (id.indexOf('|') >= 0) {
                    throw new IllegalStateException("Attachment key id must not contain '|' in " + keyFile);
                }
                KeyStatus status = KeyStatus.valueOf(parts[1]);
                Instant createdAt = Instant.parse(parts[2]);
                byte[] keyBytes = Base64.getDecoder().decode(parts[3]);
                if (keyBytes.length != KEY_BYTES) {
                    Arrays.fill(keyBytes, (byte) 0);
                    throw new IllegalStateException("Attachment key " + id + " must be 32 bytes (AES-256)");
                }
                if (status == KeyStatus.ACTIVE) {
                    activeCount++;
                }
                parsed.add(new KeyRecord(id, status, createdAt, keyBytes));
            }
            if (!seenHeader || activeCount != 1) {
                throw new IllegalStateException("Attachment keyring " + keyFile + " must have header and exactly one ACTIVE key (found " + activeCount + ")");
            }
            completed = true;
            return parsed;
        } finally {
            if (!completed) {
                for (KeyRecord record : parsed) {
                    Arrays.fill(record.rawKey(), (byte) 0);
                }
            }
        }
    }

    private void applyLoaded(List<KeyRecord> records) {
        Map<String, KeyRecord> nextKeys = new LinkedHashMap<>();
        KeyRecord nextActive = null;
        try {
            for (KeyRecord record : records) {
                if (nextKeys.put(record.keyId(), record) != null) {
                    throw new IllegalStateException("Duplicate key id " + record.keyId() + " in " + keyFile);
                }
                if (record.status() == KeyStatus.ACTIVE) {
                    if (nextActive != null) {
                        throw new IllegalStateException("Multiple ACTIVE keys in " + keyFile);
                    }
                    nextActive = record;
                }
            }
            if (nextActive == null) {
                throw new IllegalStateException("Attachment keyring has no ACTIVE key");
            }
        } catch (RuntimeException ex) {
            for (KeyRecord incoming : records) {
                Arrays.fill(incoming.rawKey(), (byte) 0);
            }
            throw ex;
        }
        for (KeyRecord old : keys.values()) {
            Arrays.fill(old.rawKey(), (byte) 0);
        }
        keys.clear();
        keys.putAll(nextKeys);
        active = nextActive;
        loaded = true;
    }

    private KeyRecord generateActive() {
        byte[] idBytes = new byte[KEY_ID_RANDOM_BYTES];
        random.nextBytes(idBytes);
        String keyId = "k-" + HexFormat.of().formatHex(idBytes);
        byte[] rawKey = new byte[KEY_BYTES];
        random.nextBytes(rawKey);
        return new KeyRecord(keyId, KeyStatus.ACTIVE, clock.instant(), rawKey);
    }

    private void persist(Path safeKeyFile, List<KeyRecord> records, boolean createNewOnly) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER).append('\n');
        for (KeyRecord record : records) {
            sb.append(record.keyId()).append(' ')
                .append(record.status().name()).append(' ')
                .append(record.createdAt().toString()).append(' ')
                .append(Base64.getEncoder().encodeToString(record.rawKey())).append('\n');
        }
        byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8);
        Path parent = safeKeyFile.getParent();
        try {
            Path targetDir = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
            if (createNewOnly) {
                vault.writePrivateTempCreateNew(targetDir, "keyring", safeKeyFile, payload, random);
            } else {
                vault.writePrivateTempAndReplace(targetDir, "keyring", safeKeyFile, payload, random);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to persist attachment keyring " + keyFile, e);
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }

    public record KeyEntry(String keyId, SecretKey secretKey) {
        public KeyEntry {
            Objects.requireNonNull(keyId, "keyId");
            Objects.requireNonNull(secretKey, "secretKey");
        }
    }

    private enum KeyStatus {
        ACTIVE, RETIRED
    }

    private record KeyRecord(String keyId, KeyStatus status, Instant createdAt, byte[] rawKey) {
        SecretKey secretKey() {
            return new SecretKeySpec(rawKey, "AES");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof KeyRecord(var otherKeyId, var otherStatus, var otherCreatedAt, var otherRawKey)
                && Objects.equals(keyId, otherKeyId)
                && status == otherStatus
                && Objects.equals(createdAt, otherCreatedAt)
                && Arrays.equals(rawKey, otherRawKey);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(keyId, status, createdAt);
            return 31 * result + Arrays.hashCode(rawKey);
        }

        @Override
        public @NonNull String toString() {
            return "KeyRecord[keyId=" + keyId + ", status=" + status + ", createdAt=" + createdAt + ", rawKey=[redacted]]";
        }
    }
}
