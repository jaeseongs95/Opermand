package io.github.jaeseongs95.opermand.app.oauth;

import java.io.Serial;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;

/**
 * Admin-page control of the OAuth operating state, its addresses, and the emergency and capacity actions.
 * Every change is applied without restart and leaves an audit event.
 */
public final class OAuthControlService {

    public static final int MAX_REASON_LENGTH = 200;
    static final String SUBJECT_STATE = "state";
    static final String SUBJECT_CONNECTIONS = "connections";
    static final String SUBJECT_PENDING_CONSENTS = "pending-consents";
    static final String SUBJECT_DCR_CLIENTS = "dcr-clients";

    private static final Logger LOG = LoggerFactory.getLogger(OAuthControlService.class);

    /** Why a control request was refused. */
    public enum Refusal {
        /** {@code BRIDGE_OAUTH_FORCE_OFF} is set: only OFF is allowed. */
        FORCED_OFF,
        /** Addresses can change only while the state is OFF. */
        URLS_LOCKED,
        /** An address is missing or not a valid https (or loopback http) URL without query or fragment. */
        INVALID_URL,
        /** The signing key directory is not configured, or the key ring could not be loaded or created. */
        KEY_RING_UNAVAILABLE,
        /** The reason is missing, too long, or contains control characters. */
        INVALID_REASON,
        /** The managed env file could not be written; nothing changed. */
        PERSIST_FAILED
    }

    /** A refused control request; nothing was changed. */
    public static final class ControlRefusedException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;
        private final Refusal refusal;

        public ControlRefusedException(Refusal refusal, String message) {
            this(refusal, message, null);
        }

        public ControlRefusedException(Refusal refusal, String message, Throwable cause) {
            super(message, cause);
            this.refusal = Objects.requireNonNull(refusal, "refusal");
        }

        public Refusal refusal() {
            return refusal;
        }
    }

    public record ControlStatus(
        OAuthOperatingMode mode,
        boolean forceOff,
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl,
        boolean keyDirectoryConfigured,
        boolean persistenceAvailable,
        long pendingConsents,
        int pendingConsentLimit,
        int pendingConsentPerClientLimit,
        long dcrClients,
        int dcrClientLimit,
        boolean dcrEnabled,
        long activeConnections
    ) {
    }

    /** Result of a state or address change; {@code persisted} is false when it applies in memory only. */
    public record ChangeResult(ControlStatus status, boolean changed, boolean persisted) {
    }

    private record RevokeAllCounts(int families, int codes, int pendingConsents) {
    }

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final Clock clock;
    private final OAuthRepository repository;
    private final OAuthKeyBootstrapService keyBootstrap;
    private final OAuthPruneService pruneService;
    private final OAuthControlPersistencePort persistence;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Object controlLock = new Object();

    public OAuthControlService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        OAuthKeyBootstrapService keyBootstrap,
        OAuthPruneService pruneService,
        ObjectProvider<OAuthControlPersistencePort> persistenceProvider,
        AuditLog auditLog,
        PlatformTransactionManager txManager
    ) {
        Objects.requireNonNull(runtime, "runtime");
        this.settings = runtime.settings();
        this.policyHolder = runtime.policyHolder();
        this.clock = runtime.clock();
        this.repository = Objects.requireNonNull(repository, "repository");
        this.keyBootstrap = Objects.requireNonNull(keyBootstrap, "keyBootstrap");
        this.pruneService = Objects.requireNonNull(pruneService, "pruneService");
        this.persistence = persistenceProvider != null ? persistenceProvider.getIfAvailable() : null;
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readTx = ro;
    }

    public ControlStatus status() {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        long[] counts = readTx.execute(status -> new long[] {
            repository.countPendingHandoffs(now),
            repository.countActiveDcrClients(),
            repository.listActiveTokenFamilies(now).size()
        });
        long[] c = counts == null ? new long[3] : counts;
        return new ControlStatus(
            snap.mode(),
            settings.forceOff(),
            snap.publicUrl(),
            snap.authorizationUrl(),
            snap.adminMcpResourceUrl(),
            settings.keyDirectory() != null,
            persistence != null,
            c[0],
            OAuthConsentService.MAX_PENDING_HANDOFFS,
            OAuthConsentService.MAX_PENDING_HANDOFFS_PER_CLIENT,
            c[1],
            policy.dcrMaxClients(),
            policy.dcrEnabled(),
            c[2]
        );
    }

    /** Switches to OFF, PAUSED or ON. */
    public ChangeResult changeMode(OAuthOperatingMode target, String changedBy) {
        Objects.requireNonNull(target, "target");
        OAuthAdminService.requireValidActor(changedBy, "changedBy");
        if (target == OAuthOperatingMode.MIXED) {
            throw new IllegalArgumentException("MIXED is not a selectable operating mode");
        }
        synchronized (controlLock) {
            OAuthServerSettings.Snapshot current = settings.snapshot();
            if (settings.forceOff() && target != OAuthOperatingMode.OFF) {
                throw new ControlRefusedException(Refusal.FORCED_OFF, "BRIDGE_OAUTH_FORCE_OFF is set");
            }
            OAuthOperatingMode from = current.mode();
            if (from == target) {
                return new ChangeResult(status(), false, false);
            }
            OAuthServerSettings.Snapshot next = current.withMode(target);
            if (target != OAuthOperatingMode.OFF) {
                requireValidUrls(next);
                ensureKeyRing();
            }
            boolean persisted = persist(next);
            settings.publish(next);
            appendStateChangedAuditSafely(
                "OAuth operating state changed from " + from + " to " + target + " by " + changedBy + savedWhere(persisted));
            LOG.info("OAuth operating state changed from {} to {}", from, target);
            return new ChangeResult(status(), true, persisted);
        }
    }

    /** Changes the three addresses; allowed only while OFF. Blank values clear an address. */
    public ChangeResult updateUrls(String publicUrl, String authorizationUrl, String adminMcpResourceUrl, String changedBy) {
        OAuthAdminService.requireValidActor(changedBy, "changedBy");
        synchronized (controlLock) {
            OAuthServerSettings.Snapshot current = settings.snapshot();
            if (current.mode() != OAuthOperatingMode.OFF) {
                throw new ControlRefusedException(Refusal.URLS_LOCKED, "Turn OAuth off before changing its addresses");
            }
            OAuthServerSettings.Snapshot next;
            try {
                next = current.withUrls(publicUrl, authorizationUrl, adminMcpResourceUrl);
                OAuthUriPolicy.validateNonEmptyUrlCrossInvariants(
                    next.publicUrl(), next.authorizationUrl(), next.adminMcpResourceUrl()
                );
            } catch (IllegalArgumentException e) {
                throw new ControlRefusedException(Refusal.INVALID_URL, e.getMessage(), e);
            }
            if (next.equals(current)) {
                return new ChangeResult(status(), false, false);
            }
            boolean persisted = persist(next);
            settings.publish(next);
            appendStateChangedAuditSafely(
                "OAuth addresses changed by " + changedBy
                    + " (public=" + next.publicUrl()
                    + ", authorization=" + next.authorizationUrl()
                    + ", adminMcpResource=" + next.adminMcpResourceUrl() + ")" + savedWhere(persisted));
            return new ChangeResult(status(), true, persisted);
        }
    }

    /** Revokes every OAuth connection, unconsumed authorization code, and pending consent; requires a reason. */
    public int revokeAllConnections(String reason, String revokedBy) {
        OAuthAdminService.requireValidActor(revokedBy, "revokedBy");
        String cleanReason = requireValidReason(reason);
        Instant now = clock.instant();
        RevokeAllCounts counts = tx.execute(status -> {
            // Sweep in forward causal order (pending handoffs -> unconsumed auth codes -> token families)
            // so concurrent approve or token-exchange transactions cannot advance past the kill-switch under READ COMMITTED.
            int pending = repository.denyAllPendingHandoffs(now, revokedBy);
            int codes = repository.invalidateAllUnconsumedAuthCodes(now);
            int families = repository.revokeAllTokenFamilies(now, revokedBy, OAuthRevocationReason.OWNER_REVOKED);
            return new RevokeAllCounts(families, codes, pending);
        });
        RevokeAllCounts resolved = counts == null ? new RevokeAllCounts(0, 0, 0) : counts;
        appendAudit(AuditAction.OAUTH_ALL_GRANTS_REVOKED, SUBJECT_CONNECTIONS,
            "Owner " + revokedBy + " disconnected all " + resolved.families() + " OAuth connections (invalidated "
                + resolved.codes() + " authorization codes, cleared " + resolved.pendingConsents() + " pending consents). Reason: " + cleanReason);
        return resolved.families();
    }

    /** Consumes every live pending consent as denied. */
    public int clearPendingConsents(String clearedBy) {
        OAuthAdminService.requireValidActor(clearedBy, "clearedBy");
        Instant now = clock.instant();
        Integer cleared = tx.execute(status -> repository.denyAllPendingHandoffs(now, clearedBy));
        int count = cleared == null ? 0 : cleared;
        appendAudit(AuditAction.OAUTH_PENDING_CONSENTS_CLEARED, SUBJECT_PENDING_CONSENTS,
            "Owner " + clearedBy + " cleared " + count + " pending OAuth consents");
        return count;
    }

    /** Revokes dynamically registered clients that were never used. */
    public int cleanupUnusedDcrClients(String cleanedBy) {
        OAuthAdminService.requireValidActor(cleanedBy, "cleanedBy");
        int count = pruneService.revokeNeverUsedDcrClients(clock.instant(), cleanedBy);
        appendAudit(AuditAction.OAUTH_UNUSED_DCR_CLEANED, SUBJECT_DCR_CLIENTS,
            "Owner " + cleanedBy + " revoked " + count + " never-used dynamically registered OAuth clients");
        return count;
    }

    private static void requireValidUrls(OAuthServerSettings.Snapshot next) {
        try {
            OAuthUriPolicy.validateConfiguredUrls(
                next.publicUrl(), next.authorizationUrl(), next.adminMcpResourceUrl(), true, true
            );
        } catch (IllegalArgumentException e) {
            throw new ControlRefusedException(Refusal.INVALID_URL, e.getMessage(), e);
        }
    }

    private void ensureKeyRing() {
        if (settings.keyDirectory() == null) {
            throw new ControlRefusedException(Refusal.KEY_RING_UNAVAILABLE, "BRIDGE_OAUTH_KEY_DIRECTORY is not configured");
        }
        try {
            keyBootstrap.ensureKeyRing();
        } catch (UncheckedIOException | UnsafeStorageException | IllegalStateException | DataAccessException | TransactionException e) {
            LOG.warn("OAuth signing key ring could not be prepared", e);
            throw new ControlRefusedException(Refusal.KEY_RING_UNAVAILABLE, "The OAuth signing key ring could not be prepared", e);
        }
    }

    private boolean persist(OAuthServerSettings.Snapshot next) {
        if (persistence == null) {
            return false;
        }
        try {
            persistence.persistControl(next);
            return true;
        } catch (UncheckedIOException | UnsafeStorageException | IllegalStateException | IllegalArgumentException e) {
            LOG.warn("OAuth operating state could not be saved to the env file", e);
            throw new ControlRefusedException(Refusal.PERSIST_FAILED, "The OAuth settings could not be saved", e);
        }
    }

    static String requireValidReason(String raw) {
        if (raw != null && OAuthTokenService.containsControlOrFormatChar(raw)) {
            throw new ControlRefusedException(Refusal.INVALID_REASON, "The reason must not contain control characters");
        }
        String reason = raw == null ? "" : raw.strip();
        if (reason.isEmpty() || reason.length() > MAX_REASON_LENGTH) {
            throw new ControlRefusedException(Refusal.INVALID_REASON, "A reason of 1.." + MAX_REASON_LENGTH + " characters is required");
        }
        return reason;
    }

    private static String savedWhere(boolean persisted) {
        return persisted ? " (saved to the env file)" : " (applied in memory only)";
    }

    private void appendAudit(AuditAction action, String subjectId, String note) {
        auditLog.append(new AuditEvent(action, new AuditSubject.OAuthSubject(subjectId), AuditActorKind.OWNER, null, AuditEvent.truncateNote(note)));
    }

    private void appendStateChangedAuditSafely(String note) {
        try {
            appendAudit(AuditAction.OAUTH_STATE_CHANGED, SUBJECT_STATE, note);
        } catch (AuditFailedException | DataAccessException e) {
            LOG.warn("Failed to record OAuth control audit event {} for {}", AuditAction.OAUTH_STATE_CHANGED, SUBJECT_STATE, e);
        }
    }
}
