package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;

/**
 * Admin lifecycle management for Ed25519 OAuth signing keys: listing, graceful retirement ({@code VERIFY_ONLY} + new {@code ACTIVE}),
 * and emergency immediate revocation ({@code force-retire} -> {@code RETIRED} with instant cache eviction).
 * Strictly separates file I/O from DB transactions ({@code A-TX-NO-FILE-IO}).
 */
@Service
public final class OAuthKeyAdminService {

    private final OAuthServerSettings settings;
    private final OAuthSigningKeyStore keyStore;
    private final OAuthRepository repository;
    private final OAuthKeyBootstrapService bootstrapService;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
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
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public List<SigningKeyRow> listKeys() {
        List<SigningKeyRow> rows = tx.execute(status -> repository.listSigningKeys());
        return rows == null ? List.of() : rows;
    }

    /**
     * Gracefully retires an {@code ACTIVE} key to {@code VERIFY_ONLY} and activates a freshly generated replacement key.
     * File generation runs outside the DB transaction; cache is updated atomically after commit.
     */
    public SigningKeyRow retireKey(OAuthKeyId keyId, String actor) {
        Objects.requireNonNull(keyId, "keyId");
        Path keyDir = requireKeyDirectory();
        SigningKeyRow existing = tx.execute(status -> repository.findSigningKey(keyId).orElse(null));
        if (existing == null || existing.state() != OAuthKeyState.ACTIVE) {
            throw new IllegalArgumentException("Signing key is not ACTIVE: " + keyId.value());
        }
        // Generate replacement key on disk BEFORE opening DB transaction.
        OAuthKeyId nextId = bootstrapService.generateKeyId();
        LoadedSigningKey replacement = keyStore.generateAndSaveKey(keyDir, nextId);
        Instant now = clock.instant();
        List<SigningKeyRow> updatedRows = tx.execute(status -> {
            int changed = repository.markSigningKeyVerifyOnly(keyId, now);
            if (changed != 1) {
                throw new IllegalStateException("Concurrent state change while retiring key " + keyId.value());
            }
            repository.insertSigningKey(new SigningKeyRow(
                replacement.keyId(), replacement.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, now, null, null
            ));
            return repository.listSigningKeys();
        });
        Map<String, LoadedSigningKey> onDisk = keyStore.loadAllKeys(keyDir);
        bootstrapService.publishSnapshot(updatedRows == null ? List.of() : updatedRows, onDisk);
        appendAuditSafely(AuditAction.OAUTH_KEY_RETIRED, keyId.value(), "Retired OAuth signing key to VERIFY_ONLY; activated " + nextId.value() + " by " + actor);
        return updatedRows.stream().filter(r -> r.keyId().equals(keyId)).findFirst().orElseThrow();
    }

    /**
     * Emergency immediate key revocation ({@code force-retire}): transitions directly to {@code RETIRED} with zero grace period,
     * activates a replacement if the target was {@code ACTIVE}, and immediately evicts the revoked key from the shared key-ring cache.
     */
    public SigningKeyRow forceRetireKey(OAuthKeyId keyId, String actor) {
        Objects.requireNonNull(keyId, "keyId");
        Path keyDir = requireKeyDirectory();
        SigningKeyRow existing = tx.execute(status -> repository.findSigningKey(keyId).orElse(null));
        if (existing == null || existing.state() == OAuthKeyState.RETIRED) {
            throw new IllegalArgumentException("Signing key is missing or already RETIRED: " + keyId.value());
        }
        LoadedSigningKey replacement = null;
        if (existing.state() == OAuthKeyState.ACTIVE) {
            OAuthKeyId nextId = bootstrapService.generateKeyId();
            replacement = keyStore.generateAndSaveKey(keyDir, nextId);
        }
        Instant now = clock.instant();
        LoadedSigningKey toInsert = replacement;
        List<SigningKeyRow> updatedRows = tx.execute(status -> {
            int changed = repository.markSigningKeyForceRetired(keyId, now);
            if (changed != 1) {
                throw new IllegalStateException("Concurrent state change while force-retiring key " + keyId.value());
            }
            if (toInsert != null) {
                repository.insertSigningKey(new SigningKeyRow(
                    toInsert.keyId(), toInsert.rawPublicKeyBase64Url(), OAuthKeyState.ACTIVE, now, null, null
                ));
            }
            return repository.listSigningKeys();
        });
        Map<String, LoadedSigningKey> onDisk = keyStore.loadAllKeys(keyDir);
        bootstrapService.publishSnapshot(updatedRows == null ? List.of() : updatedRows, onDisk);
        keyStore.deleteKeyFileIfExists(keyDir, keyId);
        appendAuditSafely(AuditAction.OAUTH_KEY_FORCE_RETIRED, keyId.value(), "Emergency force-retired OAuth signing key by " + actor);
        return updatedRows.stream().filter(r -> r.keyId().equals(keyId)).findFirst().orElseThrow();
    }

    private Path requireKeyDirectory() {
        if (settings.keyDirectory() == null) {
            throw new IllegalStateException("OAuth key directory is not configured");
        }
        return settings.keyDirectory();
    }

    private void appendAuditSafely(AuditAction action, String subjectId, String note) {
        auditLog.append(new AuditEvent(action, new AuditSubject.OAuthSubject(subjectId), AuditActorKind.OWNER, null, note));
    }
}
