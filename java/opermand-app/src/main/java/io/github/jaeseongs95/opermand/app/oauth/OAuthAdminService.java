package io.github.jaeseongs95.opermand.app.oauth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Owner console management service for OAuth 2.1 clients, active token-family connections, and runtime policy updates.
 */
public final class OAuthAdminService {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthAdminService.class);

    private final OAuthRepository repository;
    private final OAuthUriPolicy uriPolicy;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthPolicyPersistencePort policyPersistence;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;
    private final SecureRandom random;
    private final Object policyLock = new Object();

    public OAuthAdminService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        ObjectProvider<OAuthPolicyPersistencePort> policyPersistenceProvider,
        AuditLog auditLog,
        PlatformTransactionManager txManager
    ) {
        Objects.requireNonNull(runtime, "runtime");
        this.uriPolicy = runtime.uriPolicy();
        this.policyHolder = runtime.policyHolder();
        this.clock = runtime.clock();
        this.random = runtime.random();
        this.repository = Objects.requireNonNull(repository, "repository");
        this.policyPersistence = policyPersistenceProvider != null ? policyPersistenceProvider.getIfAvailable() : null;
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readTx = ro;
    }

    public record RegisteredClient(ClientRow client, String oneTimeClientSecret) {
    }

    private record RevokeClientCounts(int families, int codes, int pendingConsents) {
    }

    public List<ClientRow> listClients() {
        List<ClientRow> rows = readTx.execute(_ -> repository.listClients());
        return rows == null ? List.of() : rows;
    }

    public RegisteredClient registerManualClient(
        String clientName,
        List<String> redirectUris,
        OAuthClientAuthMethod authMethod,
        String createdBy
    ) {
        String normalizedName = validateClientName(clientName);
        List<String> normalizedUris = validateManualRedirectUris(redirectUris);
        Objects.requireNonNull(authMethod, "authMethod");
        requireValidActor(createdBy, "createdBy");

        OAuthClientId clientId = new OAuthClientId(OAuthProtocolConstants.CLIENT_ID_PREFIX + OAuthTokens.randomOpaqueToken(random, 16));
        String oneTimeSecret = authMethod.isConfidential()
            ? OAuthProtocolConstants.CLIENT_SECRET_PREFIX + OAuthTokens.randomOpaqueToken(random, 32)
            : null;
        String secretHash = oneTimeSecret == null ? null : OAuthTokens.sha256Hex(oneTimeSecret);
        Instant now = clock.instant();
        ClientRow row = new ClientRow(
            clientId, secretHash, normalizedName, normalizedUris,
            OAuthRegistrationKind.MANUAL, authMethod, now, createdBy, null, null, null
        );
        tx.executeWithoutResult(_ -> repository.insertClient(row));
        appendAuditSafely(new AuditEvent(
            AuditAction.OAUTH_CLIENT_ADDED,
            new AuditSubject.OAuthSubject(clientId.value()),
            AuditActorKind.OWNER,
            null,
            AuditEvent.truncateNote("Registered manual OAuth client " + normalizedName + " (" + authMethod.wire() + ")")
        ));
        return new RegisteredClient(row, oneTimeSecret);
    }

    public ClientRow updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris, String updatedBy) {
        Objects.requireNonNull(clientId, "clientId");
        String normalizedName = validateClientName(clientName);
        List<String> normalizedUris = validateManualRedirectUris(redirectUris);
        requireValidActor(updatedBy, "updatedBy");
        ClientRow updated = tx.execute(_ -> {
            int count = repository.updateManualClient(clientId, normalizedName, normalizedUris);
            if (count != 1) {
                throw new IllegalArgumentException("Active manual OAuth client not found: " + clientId.value());
            }
            return repository.findClient(clientId).orElseThrow();
        });
        appendAuditSafely(new AuditEvent(
            AuditAction.OAUTH_CLIENT_EDITED,
            new AuditSubject.OAuthSubject(clientId.value()),
            AuditActorKind.OWNER,
            null,
            AuditEvent.truncateNote("Updated manual OAuth client " + normalizedName + " by " + updatedBy)
        ));
        return updated;
    }

    public int revokeClient(OAuthClientId clientId, String revokedBy) {
        Objects.requireNonNull(clientId, "clientId");
        requireValidActor(revokedBy, "revokedBy");
        Instant now = clock.instant();
        RevokeClientCounts counts = tx.execute(_ -> {
            // Revoke the client row first, then sweep pending handoffs -> unconsumed auth codes -> token families
            // in forward causal order so concurrent consent approvals or token exchanges cannot advance past revocation.
            int changed = repository.revokeClient(clientId, now, revokedBy);
            if (changed != 1) {
                throw new IllegalArgumentException("Active OAuth client not found: " + clientId.value());
            }
            int pending = repository.denyPendingHandoffsByClient(clientId, now, revokedBy);
            int codes = repository.invalidateUnconsumedAuthCodesByClient(clientId, now);
            int families = repository.revokeTokenFamiliesByClient(clientId, now, revokedBy, OAuthRevocationReason.CLIENT_REVOKED);
            return new RevokeClientCounts(families, codes, pending);
        });
        RevokeClientCounts resolved = counts == null ? new RevokeClientCounts(0, 0, 0) : counts;
        appendAuditSafely(new AuditEvent(
            AuditAction.OAUTH_CLIENT_REVOKED,
            new AuditSubject.OAuthSubject(clientId.value()),
            AuditActorKind.OWNER,
            null,
            AuditEvent.truncateNote("Revoked OAuth client and cascaded " + resolved.families() + " active token families (invalidated "
                + resolved.codes() + " authorization codes, cleared " + resolved.pendingConsents() + " pending consents)")
        ));
        return resolved.families();
    }

    public List<TokenFamilyRow> listActiveConnections() {
        Instant now = clock.instant();
        List<TokenFamilyRow> rows = readTx.execute(_ -> repository.listActiveTokenFamilies(now));
        return rows == null ? List.of() : rows;
    }

    public void revokeConnection(OAuthFamilyId familyId, String revokedBy) {
        Objects.requireNonNull(familyId, "familyId");
        requireValidActor(revokedBy, "revokedBy");
        Instant now = clock.instant();
        int changed = tx.execute(_ -> repository.revokeTokenFamily(familyId, now, revokedBy, OAuthRevocationReason.OWNER_REVOKED));
        if (changed != 1) {
            throw new IllegalArgumentException("Active OAuth connection not found: " + familyId.value());
        }
        appendAuditSafely(new AuditEvent(
            AuditAction.OAUTH_GRANT_REVOKED,
            new AuditSubject.OAuthSubject(familyId.value()),
            AuditActorKind.OWNER,
            null,
            "Owner revoked OAuth token family"
        ));
    }

    public boolean updateRuntimePolicy(OAuthRuntimePolicy next, String updatedBy) {
        Objects.requireNonNull(next, "next");
        requireValidActor(updatedBy, "updatedBy");
        AuditEvent auditEvent = new AuditEvent(
            AuditAction.OAUTH_POLICY_UPDATED,
            new AuditSubject.OAuthSubject(OAuthProtocolConstants.SUBJECT_POLICY),
            AuditActorKind.OWNER,
            null,
            buildPolicyUpdateAuditNote(next, updatedBy)
        );
        boolean persistedToEnv;
        synchronized (policyLock) {
            persistedToEnv = policyPersistence != null && policyPersistence.persistPolicy(next);
            policyHolder.update(next);
        }
        appendAuditSafely(auditEvent);
        return persistedToEnv;
    }

    private void appendAuditSafely(AuditEvent event) {
        try {
            auditLog.append(event);
        } catch (AuditFailedException | DataAccessException e) {
            LOG.warn("Failed to append OAuth admin audit event {} for {}", event.action(), event.subject(), e);
        }
    }

    static void requireValidActor(String actor, String field) {
        if (actor != null && Utf8Text.hasInvalidOrHiddenCharacters(actor)) {
            throw new IllegalArgumentException(field + " must not contain control, format, or invalid Unicode characters");
        }
    }

    private static String buildPolicyUpdateAuditNote(OAuthRuntimePolicy next, String updatedBy) {
        String header = "Updated OAuth runtime policy by " + updatedBy
            + " (accessTtl=" + next.accessTokenTtl().toSeconds()
            + "s, refreshTtl=" + next.refreshTokenTtl().toSeconds()
            + "s, authCodeTtl=" + next.authCodeTtl().toSeconds()
            + "s, handoffTtl=" + next.handoffTtl().toSeconds()
            + "s, dcrEnabled=" + next.dcrEnabled()
            + ", dcrMaxClients=" + next.dcrMaxClients()
            + ", pruneRetention=" + next.pruneRetention().toSeconds()
            + "s, dcrRedirectHostsCount=" + next.dcrRedirectHosts().size()
            + ", dcrRedirectHosts=[";
        String hostsCsv = next.dcrRedirectHostsCsv();
        String full = header + hostsCsv + "])";
        if (full.length() <= AuditEvent.MAX_NOTE_CHARS) {
            return full;
        }
        String suffix = "...])";
        int availableForHosts = AuditEvent.MAX_NOTE_CHARS - header.length() - suffix.length();
        if (availableForHosts <= 0) {
            return AuditEvent.truncateNote(header + "])");
        }
        return header + AuditEvent.truncateNote(hostsCsv, availableForHosts) + suffix;
    }

    private String validateClientName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("client_name must be 1..200 characters");
        }
        if (OAuthTokenService.containsControlOrFormatChar(raw)) {
            throw new IllegalArgumentException("client_name must not contain control or format characters");
        }
        Utf8Text text = new Utf8Text(raw);
        if (text.isBlank()) {
            throw new IllegalArgumentException("client_name must be 1..200 characters");
        }
        String trimmed = text.trimmed().value();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            throw new IllegalArgumentException("client_name must be 1..200 characters");
        }
        return trimmed;
    }

    private List<String> validateManualRedirectUris(List<String> uris) {
        if (uris == null || uris.isEmpty() || uris.size() > 10) {
            throw new IllegalArgumentException("Between 1 and 10 redirect_uris are required");
        }
        for (String raw : uris) {
            if (raw == null) {
                throw new IllegalArgumentException("Redirect URI must be 1..2000 characters");
            }
            if (OAuthTokenService.containsControlOrFormatChar(raw)) {
                throw new IllegalArgumentException("redirect_uri must not contain control or format characters");
            }
            if (new Utf8Text(raw).hasOuterWhitespace()) {
                throw new IllegalArgumentException("Redirect URI must not have leading or trailing whitespace");
            }
        }
        List<String> cleaned = uris.stream().distinct().toList();
        for (String uri : cleaned) {
            uriPolicy.validateRedirectUriForRegistration(uri, OAuthRegistrationKind.MANUAL);
        }
        return cleaned;
    }
}
