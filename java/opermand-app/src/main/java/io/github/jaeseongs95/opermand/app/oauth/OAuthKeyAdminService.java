package io.github.jaeseongs95.opermand.app.oauth;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;

/**
 * Admin lifecycle management for Ed25519 OAuth signing keys: listing, graceful retirement ({@code VERIFY_ONLY} + new {@code ACTIVE}),
 * and emergency immediate revocation ({@code force-retire} -> {@code RETIRED} with instant cache eviction).
 * Strictly separates file I/O from DB transactions ({@code A-TX-NO-FILE-IO}) and cleans up unused key files on DB failures or races.
 */
public final class OAuthKeyAdminService {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthKeyAdminService.class);

    private final OAuthServerSettings settings;
    private final OAuthSigningKeyStore keyStore;
    private final OAuthRepository repository;
    private final OAuthKeyBootstrapService bootstrapService;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;

    public OAuthKeyAdminService(
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthRepository repository,
        OAuthKeyBootstrapService bootstrapService,
        AuditLog auditLog,
        PlatformTransactionManager txManager,
        Clock clock
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.keyStore = Objects.requireNonNull(keyStore, "keyStore");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.bootstrapService = Objects.requireNonNull(bootstrapService, "bootstrapService");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public List<SigningKeyRow> listKeys() {
        List<SigningKeyRow> rows = readTx.execute(_ -> repository.listSigningKeys());
        return rows == null ? List.of() : rows;
    }

    /**
     * Gracefully retires an {@code ACTIVE} key to {@code VERIFY_ONLY} and activates a freshly generated replacement key.
     * File generation runs outside the DB transaction; orphan key files are cleaned up on DB failure.
     */
    public SigningKeyRow retireKey(OAuthKeyId keyId, String actor) {
        Objects.requireNonNull(keyId, "keyId");
        OAuthAdminService.requireValidActor(actor, "actor");
        Path keyDir = requireKeyDirectory();
        SigningKeyRow existing = readTx.execute(_ -> repository.findSigningKey(keyId).orElse(null));
        if (existing == null || existing.state() != OAuthKeyState.ACTIVE) {
            throw new IllegalArgumentException("Signing key is not ACTIVE: " + keyId.value());
        }
        OAuthKeyId nextId = bootstrapService.generateKeyId();
        LoadedSigningKey replacement = keyStore.generateAndSaveKey(keyDir, nextId);
        Instant now = clock.instant();
        List<SigningKeyRow> updatedRows;
        try {
            updatedRows = tx.execute(_ -> {
                int changed = repository.markSigningKeyVerifyOnly(keyId, now);
                if (changed != 1) {
                    throw new IllegalStateException("Concurrent state change while retiring key " + keyId.value());
                }
                repository.insertSigningKey(new SigningKeyRow(
                    replacement.keyId(), replacement.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, now, null, null
                ));
                return repository.listSigningKeys();
            });
        } catch (RuntimeException | Error e) {
            deleteKeyFileSafely(keyDir, replacement.keyId(), e);
            throw e;
        }
        List<SigningKeyRow> safeRows = updatedRows == null ? List.of() : updatedRows;
        bootstrapService.reloadAndPublishKeyRing();
        appendAuditSafely(AuditAction.OAUTH_KEY_RETIRED, keyId.value(), "Retired OAuth signing key to VERIFY_ONLY; activated " + nextId.value() + " by " + actor);
        return safeRows.stream().filter(r -> r.keyId().equals(keyId)).findFirst().orElseThrow();
    }

    private record ForceRetireOutcome(List<SigningKeyRow> rows, boolean replacementInserted) {
    }

    /**
     * Emergency immediate key revocation ({@code force-retire}): transitions directly to {@code RETIRED} with zero grace period,
     * activates a replacement only if the target is still {@code ACTIVE} inside the transaction, and cleans up any unused file.
     */
    public SigningKeyRow forceRetireKey(OAuthKeyId keyId, String actor) {
        Objects.requireNonNull(keyId, "keyId");
        OAuthAdminService.requireValidActor(actor, "actor");
        Path keyDir = requireKeyDirectory();
        SigningKeyRow existing = readTx.execute(_ -> repository.findSigningKey(keyId).orElse(null));
        if (existing == null || existing.state() == OAuthKeyState.RETIRED) {
            throw new IllegalArgumentException("Signing key is missing or already RETIRED: " + keyId.value());
        }
        LoadedSigningKey replacement = existing.state() == OAuthKeyState.ACTIVE
            ? keyStore.generateAndSaveKey(keyDir, bootstrapService.generateKeyId())
            : null;
        Instant now = clock.instant();
        ForceRetireOutcome outcome;
        try {
            outcome = tx.execute(_ -> executeForceRetireTransaction(keyId, replacement, now));
        } catch (RuntimeException | Error e) {
            if (replacement != null) {
                deleteKeyFileSafely(keyDir, replacement.keyId(), e);
            }
            throw e;
        }
        if (replacement != null && (outcome == null || !outcome.replacementInserted())) {
            deleteKeyFileSafely(keyDir, replacement.keyId());
        }
        List<SigningKeyRow> safeRows = outcome == null ? List.of() : outcome.rows();
        bootstrapService.runWithKeyRingLock(() -> {
            bootstrapService.reloadAndPublishKeyRing();
            deleteKeyFileSafely(keyDir, keyId);
        });
        appendAuditSafely(AuditAction.OAUTH_KEY_FORCE_RETIRED, keyId.value(), "Emergency force-retired OAuth signing key by " + actor);
        return safeRows.stream().filter(r -> r.keyId().equals(keyId)).findFirst().orElseThrow();
    }

    private ForceRetireOutcome executeForceRetireTransaction(OAuthKeyId keyId, LoadedSigningKey replacement, Instant now) {
        SigningKeyRow current = repository.findSigningKey(keyId).orElse(null);
        if (current == null || current.state() == OAuthKeyState.RETIRED) {
            throw new IllegalStateException("Concurrent state change while force-retiring key " + keyId.value());
        }
        boolean wasActive = current.state() == OAuthKeyState.ACTIVE;
        if (wasActive && replacement == null) {
            throw new IllegalStateException("Key transitioned to ACTIVE concurrently; retry force-retire for " + keyId.value());
        }
        int changed = repository.markSigningKeyForceRetired(keyId, now);
        if (changed != 1) {
            throw new IllegalStateException("Concurrent state change while force-retiring key " + keyId.value());
        }
        boolean inserted = false;
        if (wasActive) {
            repository.insertSigningKey(new SigningKeyRow(
                replacement.keyId(), replacement.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, now, null, null
            ));
            inserted = true;
        }
        return new ForceRetireOutcome(repository.listSigningKeys(), inserted);
    }

    private Path requireKeyDirectory() {
        if (settings.keyDirectory() == null) {
            throw new IllegalStateException("OAuth key directory is not configured");
        }
        return settings.keyDirectory();
    }

    private void deleteKeyFileSafely(Path keyDir, OAuthKeyId keyId) {
        deleteKeyFileSafely(keyDir, keyId, null);
    }

    private void deleteKeyFileSafely(Path keyDir, OAuthKeyId keyId, Throwable primary) {
        try {
            keyStore.deleteKeyFileIfExists(keyDir, keyId);
        } catch (UncheckedIOException | UnsafeStorageException e) {
            if (primary != null) {
                primary.addSuppressed(e);
            }
            LOG.warn("Failed to delete OAuth signing key file {}", keyId.value(), e);
        } catch (RuntimeException | Error e) {
            if (primary != null) {
                primary.addSuppressed(e);
            }
            LOG.warn("Unexpected failure deleting OAuth signing key file {}", keyId.value(), e);
        }
    }

    private void appendAuditSafely(AuditAction action, String subjectId, String note) {
        try {
            auditLog.append(new AuditEvent(
                action,
                new AuditSubject.OAuthSubject(subjectId),
                AuditActorKind.OWNER,
                null,
                AuditEvent.truncateNote(note)
            ));
        } catch (AuditFailedException | DataAccessException e) {
            LOG.warn("Failed to record OAuth key audit event {} for {}", action, subjectId, e);
        }
    }
}
