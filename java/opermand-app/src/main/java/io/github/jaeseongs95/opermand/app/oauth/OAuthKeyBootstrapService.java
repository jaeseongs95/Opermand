package io.github.jaeseongs95.opermand.app.oauth;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;

/**
 * Bootstraps Ed25519 OAuth signing keys at startup ({@link StartupStep#OAUTH}).
 * Strictly obeys {@code A-TX-NO-FILE-IO}: all file I/O runs outside database transactions,
 * followed by short DB synchronization transactions and atomic publication into {@link OAuthServerSettings.KeyRingHolder}.
 */
public final class OAuthKeyBootstrapService implements StartupStep {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthKeyBootstrapService.class);
    private static final HexFormat HEX = HexFormat.of();

    private final OAuthServerSettings settings;
    private final OAuthSigningKeyStore keyStore;
    private final OAuthRepository repository;
    private final OAuthServerSettings.KeyRingHolder keyRingHolder;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;
    private final SecureRandom random;
    private final ReentrantLock keyRingLock = new ReentrantLock();

    public OAuthKeyBootstrapService(
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthRepository repository,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        PlatformTransactionManager txManager,
        Clock clock,
        SecureRandom random
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.keyStore = Objects.requireNonNull(keyStore, "keyStore");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.keyRingHolder = Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
    }

    @Override
    public void run() {
        keyRingLock.lock();
        try {
            if (!settings.mcpOAuthEnabled()) {
                keyRingHolder.publish(OAuthKeyRingSnapshot.EMPTY);
                return;
            }
            loadOrCreateKeyRingLocked();
        } finally {
            keyRingLock.unlock();
        }
    }

    /**
     * Makes sure an active signing key is loaded before OAuth is switched on at runtime.
     * Does nothing when a key ring with an active key is already published; otherwise loads the keys on disk and
     * creates the first active key when none is registered.
     */
    public void ensureKeyRing() {
        keyRingLock.lock();
        try {
            if (keyRingHolder.current().activeKey().isPresent()) {
                return;
            }
            loadOrCreateKeyRingLocked();
        } finally {
            keyRingLock.unlock();
        }
    }

    void runWithKeyRingLock(Runnable action) {
        keyRingLock.lock();
        try {
            action.run();
        } finally {
            keyRingLock.unlock();
        }
    }

    /**
     * Reloads committed signing key metadata from the database and key files from disk under a single serialization
     * lock, publishing an atomic snapshot so older snapshots can never overwrite a newer key retirement or rotation.
     */
    void reloadAndPublishKeyRing() {
        keyRingLock.lock();
        try {
            Path keyDir = settings.keyDirectory();
            if (keyDir == null) {
                return;
            }
            // Read latest committed DB state first, then load disk keys outside any DB transaction.
            // Because replacement keys are persisted before DB commit and retired key files are removed only after
            // publication, DB-then-disk under keyRingLock keeps active keys present and prevents retired key resurrection.
            List<SigningKeyRow> latestRows = readTx.execute(_ -> repository.listSigningKeys());
            Map<String, LoadedSigningKey> onDisk = keyStore.loadAllKeys(keyDir);
            publishSnapshotLocked(latestRows == null ? List.of() : latestRows, onDisk);
        } finally {
            keyRingLock.unlock();
        }
    }

    private void loadOrCreateKeyRingLocked() {
        Path keyDir = Objects.requireNonNull(settings.keyDirectory(), "BRIDGE_OAUTH_KEY_DIRECTORY must be configured when OAuth is enabled");
        // Phase 1 (file I/O outside any DB transaction): verify directory & load existing key files.
        Map<String, LoadedSigningKey> onDisk = new LinkedHashMap<>(keyStore.loadAllKeys(keyDir));

        // Phase 2 (short read DB tx): inspect persisted key metadata.
        List<SigningKeyRow> dbRows = readTx.execute(_ -> repository.listSigningKeys());
        SigningKeyRow activeDbRow = dbRows == null ? null : dbRows.stream()
            .filter(r -> r.state() == OAuthKeyState.ACTIVE)
            .findFirst()
            .orElse(null);

        LoadedSigningKey newlyGenerated = null;
        if (activeDbRow == null) {
            // File I/O outside any DB transaction: generate & persist a new active Ed25519 key.
            OAuthKeyId newKeyId = generateKeyId();
            newlyGenerated = keyStore.generateAndSaveKey(keyDir, newKeyId);
            onDisk.put(newKeyId.value(), newlyGenerated);
        } else if (!onDisk.containsKey(activeDbRow.keyId().value())) {
            throw new IllegalStateException("Active OAuth signing key " + activeDbRow.keyId().value()
                + " is registered in the database but missing from key directory " + keyDir);
        }

        // Phase 3 (short write DB tx): register newly generated key if needed, then reload rows.
        LoadedSigningKey toInsert = newlyGenerated;
        List<SigningKeyRow> finalRows;
        try {
            finalRows = tx.execute(_ -> {
                if (toInsert != null) {
                    Instant now = clock.instant();
                    repository.insertSigningKey(new SigningKeyRow(
                        toInsert.keyId(), toInsert.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, now, null, null
                    ));
                }
                return repository.listSigningKeys();
            });
        } catch (RuntimeException | Error e) {
            if (toInsert != null) {
                deleteKeyFileSafely(keyDir, toInsert.keyId(), e);
            }
            throw e;
        }

        publishSnapshotLocked(finalRows == null ? List.of() : finalRows, onDisk);
        LOG.info("OAuth 2.1 Ed25519 signing key ring initialized ({} active/verify keys).", keyRingHolder.current().jwksKeys().size());
    }

    public OAuthKeyId generateKeyId() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        return new OAuthKeyId("k_" + HEX.formatHex(bytes));
    }

    private void publishSnapshotLocked(List<SigningKeyRow> dbRows, Map<String, LoadedSigningKey> onDisk) {
        LoadedSigningKey active = null;
        Map<String, LoadedSigningKey> verifyMap = new LinkedHashMap<>();
        for (SigningKeyRow row : dbRows) {
            if (row.state() == OAuthKeyState.RETIRED) {
                continue;
            }
            LoadedSigningKey loaded = onDisk.get(row.keyId().value());
            if (loaded == null) {
                if (row.state() == OAuthKeyState.ACTIVE) {
                    throw new IllegalStateException("Active OAuth signing key file is missing on disk: " + row.keyId().value());
                }
                continue;
            }
            if (!loaded.rawPublicKeyBase64Url().equals(row.publicKeyBase64Url())) {
                throw new IllegalStateException("Public key mismatch between DB and disk for OAuth key " + row.keyId().value());
            }
            verifyMap.put(row.keyId().value(), loaded);
            if (row.state() == OAuthKeyState.ACTIVE) {
                active = loaded;
            }
        }
        if (active == null) {
            LOG.warn("Published OAuth signing key ring snapshot without an ACTIVE signing key ({} verify keys).", verifyMap.size());
        }
        keyRingHolder.publish(new OAuthKeyRingSnapshot(active, verifyMap));
    }

    private void deleteKeyFileSafely(Path keyDir, OAuthKeyId keyId, Throwable primary) {
        try {
            keyStore.deleteKeyFileIfExists(keyDir, keyId);
        } catch (UncheckedIOException | UnsafeStorageException e) {
            primary.addSuppressed(e);
            LOG.warn("Failed to clean up unregistered OAuth signing key file {}", keyId.value(), e);
        } catch (RuntimeException | Error e) {
            primary.addSuppressed(e);
            LOG.warn("Unexpected failure cleaning up unregistered OAuth signing key file {}", keyId.value(), e);
        }
    }
}
