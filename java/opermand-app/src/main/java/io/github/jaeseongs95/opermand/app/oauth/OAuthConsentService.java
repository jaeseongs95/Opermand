package io.github.jaeseongs95.opermand.app.oauth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Browser-bound OAuth 2.1 consent &amp; handoff service (Consent Fixation / Open Redirect defense).
 * Uses atomic CAS 1 to consume single-use handoff cookies and issue short-lived authorization codes.
 *
 * <p>Hardening invariants: a decision must name the pending consent it was shown ({@code consentId}), so a handoff
 * cookie swapped by a later unauthenticated {@code /oauth/authorize} cannot be approved from an already open consent
 * screen; dynamically registered clients may only redirect to loopback or to hosts on the owner's allowlist; and the
 * pending-handoff caps (global and per client) are checked and taken under one lock so concurrent requests cannot
 * overshoot them.</p>
 */
public final class OAuthConsentService {

    public static final int MAX_PENDING_HANDOFFS = 256;
    static final String PAUSED_MESSAGE = "OAuth authorization is paused";
    public static final int MAX_PENDING_HANDOFFS_PER_CLIENT = 16;
    private static final Logger LOG = LoggerFactory.getLogger(OAuthConsentService.class);
    private static final int MAX_STATE_LENGTH = 1000;
    private static final String MSG_HANDOFF_CONSUMED = "Consent handoff already consumed";
    private static final Pattern INVALID_OWNER_ID_CHARS = Pattern.compile("[^a-z0-9._-]");

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthRepository repository;
    private final AuditLog auditLog;
    private final OAuthUriPolicy uriPolicy;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;
    private final SecureRandom random;
    /** Serializes count-then-insert of pending handoffs within this Opermand process. */
    private final Object handoffCapacityLock = new Object();

    public OAuthConsentService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        AuditLog auditLog,
        PlatformTransactionManager txManager
    ) {
        Objects.requireNonNull(runtime, "runtime");
        this.settings = runtime.settings();
        this.policyHolder = runtime.policyHolder();
        this.uriPolicy = runtime.uriPolicy();
        this.clock = runtime.clock();
        this.random = runtime.random();
        this.repository = Objects.requireNonNull(repository, "repository");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readTx = ro;
    }

    public record AuthorizeRequest(
        String clientId,
        String redirectUri,
        String responseType,
        String codeChallenge,
        String codeChallengeMethod,
        String resource,
        String scope,
        String state
    ) {
    }

    public sealed interface HandoffResult permits HandoffResult.Created, HandoffResult.Rejected {
        record Created(String rawHandoffToken, long ttlSeconds) implements HandoffResult {
        }

        record Rejected(OAuthProtocolError error, String message) implements HandoffResult {
        }
    }

    public record ConsentSummary(
        String consentId,
        String clientId,
        String clientName,
        OAuthRegistrationKind registrationKind,
        String redirectUri,
        String redirectHost,
        String resourceUri,
        List<String> scopes,
        String suggestedOwnerId,
        Instant expiresAt
    ) {
    }

    public sealed interface ConsentDecisionResult
        permits ConsentDecisionResult.Redirect, ConsentDecisionResult.DeniedLocally, ConsentDecisionResult.Rejected, ConsentDecisionResult.ConsentChanged {
        record Redirect(String redirectUrl) implements ConsentDecisionResult {
        }

        /** The pending consent was denied and consumed without redirecting to a disallowed DCR host. */
        record DeniedLocally() implements ConsentDecisionResult {
        }

        /** The browser's pending consent is no longer the one the owner was shown; nothing was consumed. */
        record ConsentChanged() implements ConsentDecisionResult {
        }

        record Rejected(OAuthProtocolError error, String message) implements ConsentDecisionResult {
        }
    }

    private record ValidatedAuthorizeInput(OAuthClientId clientId, String normalizedResource, Set<OAuthScope> scopes) {
    }

    public HandoffResult createHandoff(AuthorizeRequest req) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        HandoffResult.Rejected validationError = validateAuthorizeParams(req, snap);
        if (validationError != null) {
            return validationError;
        }
        ValidatedAuthorizeInput validated = resolveAuthorizeInput(req);
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        synchronized (handoffCapacityLock) {
            return tx.execute(_ -> persistHandoff(req, validated, policy, now));
        }
    }

    private HandoffResult.Rejected validateAuthorizeParams(AuthorizeRequest req, OAuthServerSettings.Snapshot snap) {
        if (!snap.adminOAuthEnabled()) {
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Admin OAuth is disabled");
        }
        if (snap.paused()) {
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, PAUSED_MESSAGE);
        }
        if (!OAuthProtocolConstants.RESPONSE_TYPE_CODE.equals(req.responseType())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "response_type must be code");
        }
        if (!OAuthProtocolConstants.PKCE_METHOD_S256.equals(req.codeChallengeMethod())
            || !OAuthTokens.isValidPkceChallenge(req.codeChallenge())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "PKCE S256 code_challenge is required");
        }
        if (req.state() != null) {
            if (req.state().length() > MAX_STATE_LENGTH) {
                return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "state is too long");
            }
            if (Utf8Text.hasInvalidOrHiddenCharacters(req.state())) {
                return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "state must not contain control, format, or invalid Unicode characters");
            }
        }
        if (!isValidClientId(req.clientId())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Unknown client_id");
        }
        if (!matchesConfiguredResource(req.resource(), snap)) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_TARGET, "Invalid or mismatched resource parameter");
        }
        return validateRequestedScopes(req.scope());
    }

    private static boolean isValidClientId(String rawClientId) {
        return OAuthClientId.isValid(rawClientId);
    }

    private boolean matchesConfiguredResource(String requestedResource, OAuthServerSettings.Snapshot snap) {
        try {
            String expected = uriPolicy.normalizeResourceUrl(snap.adminMcpResourceUrl());
            String requested = uriPolicy.normalizeResourceUrl(requestedResource);
            return expected.equals(requested);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static HandoffResult.Rejected validateRequestedScopes(String rawScope) {
        try {
            Set<OAuthScope> scopes = parseScopesOrDefault(rawScope);
            if (!scopes.contains(OAuthScope.MCP_TOOLS)) {
                return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "mcp:tools scope is required");
            }
            return null;
        } catch (IllegalArgumentException e) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "Unsupported scope");
        }
    }

    private ValidatedAuthorizeInput resolveAuthorizeInput(AuthorizeRequest req) {
        return new ValidatedAuthorizeInput(
            new OAuthClientId(req.clientId()),
            uriPolicy.normalizeResourceUrl(req.resource()),
            parseScopesOrDefault(req.scope())
        );
    }

    private static Set<OAuthScope> parseScopesOrDefault(String rawScope) {
        return (rawScope == null || rawScope.isBlank())
            ? Set.of(OAuthScope.MCP_TOOLS)
            : OAuthScope.parseSpaceDelimited(rawScope);
    }

    private HandoffResult persistHandoff(
        AuthorizeRequest req,
        ValidatedAuthorizeInput validated,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        ClientRow client = repository.findClient(validated.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Unknown or revoked client");
        }
        if (req.redirectUri() == null || Utf8Text.hasInvalidOrHiddenCharacters(req.redirectUri())
            || !uriPolicy.matchesRegisteredRedirectUri(req.redirectUri(), client.redirectUris(), client.registrationKind())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI, "redirect_uri is not registered for client");
        }
        if (client.registrationKind() == OAuthRegistrationKind.DCR
            && !uriPolicy.isAllowedDcrRedirect(req.redirectUri(), policy)) {
            LOG.warn("OAuth authorization refused for DCR client {}: redirect_uri host '{}' is not on BRIDGE_OAUTH_DCR_REDIRECT_HOSTS",
                validated.clientId().value(), safeHostOf(req.redirectUri()));
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI,
                "redirect_uri host is not allowed for dynamically registered clients");
        }
        if (repository.countPendingHandoffs(now) >= MAX_PENDING_HANDOFFS) {
            LOG.warn("OAuth authorization refused: the global limit of {} pending consents is reached", MAX_PENDING_HANDOFFS);
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Too many pending authorization handoffs");
        }
        if (repository.countPendingHandoffsByClient(validated.clientId(), now) >= MAX_PENDING_HANDOFFS_PER_CLIENT) {
            LOG.warn("OAuth authorization refused: client {} already has {} pending consents",
                validated.clientId().value(), MAX_PENDING_HANDOFFS_PER_CLIENT);
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Too many pending authorization handoffs for this client");
        }
        String rawHandoff = OAuthTokens.randomOpaqueToken(random, 32);
        String handoffHash = OAuthTokens.sha256Hex(rawHandoff);
        Instant handoffExp = now.plus(policy.handoffTtl());
        repository.insertHandoff(new AuthCodeRow(
            OAuthAuthCodeId.random(),
            handoffHash,
            null,
            validated.clientId(),
            null,
            null,
            req.redirectUri(),
            req.state(),
            req.codeChallenge(),
            validated.normalizedResource(),
            OAuthScope.formatSpaceDelimited(validated.scopes()),
            now,
            handoffExp,
            null,
            null,
            null,
            null
        ));
        return new HandoffResult.Created(rawHandoff, policy.handoffTtl().toSeconds());
    }

    /** Server-side check for {@code GET /api/session} (called only on authenticated owner sessions). */
    public boolean hasPendingHandoff(String rawHandoffCookie) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        if (!snap.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return false;
        }
        String hash = OAuthTokens.sha256Hex(rawHandoffCookie);
        Instant now = clock.instant();
        return Boolean.TRUE.equals(readTx.execute(_ -> repository.existsUnconsumedHandoff(hash, now)));
    }

    public Optional<ConsentSummary> currentConsent(String rawHandoffCookie) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        if (!snap.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return Optional.empty();
        }
        String hash = OAuthTokens.sha256Hex(rawHandoffCookie);
        Instant now = clock.instant();
        return readTx.execute(_ -> loadConsentSummary(hash, now));
    }

    private Optional<ConsentSummary> loadConsentSummary(String handoffHash, Instant now) {
        AuthCodeRow row = repository.findAuthCodeByHandoffHash(handoffHash).orElse(null);
        if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
            return Optional.empty();
        }
        ClientRow client = repository.findClient(row.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return Optional.empty();
        }
        List<String> scopes = OAuthScope.parseSpaceDelimited(row.grantedScopes()).stream()
            .map(OAuthScope::wire)
            .toList();
        return Optional.of(new ConsentSummary(
            row.id().value(),
            client.clientId().value(),
            client.clientName(),
            client.registrationKind(),
            row.redirectUri(),
            uriPolicy.hostOf(row.redirectUri()),
            row.resourceUri(),
            scopes,
            suggestOwnerId(client.clientId()),
            row.handoffExpiresAt()
        ));
    }

    /** The id of the browser's current pending consent, if any (the value a consent screen echoes back). */
    public Optional<String> pendingConsentId(String rawHandoffCookie) {
        return currentConsent(rawHandoffCookie).map(ConsentSummary::consentId);
    }

    /**
     * Approves or denies the browser's pending consent. {@code expectedConsentId} is the {@link ConsentSummary#consentId()}
     * the owner was shown; when the cookie now points at another pending consent the decision is refused with
     * {@link ConsentDecisionResult.ConsentChanged} and nothing is consumed.
     */
    public ConsentDecisionResult decideConsent(
        String rawHandoffCookie,
        String expectedConsentId,
        boolean approve,
        String requestedOwnerId,
        String approvedBy
    ) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        if (!snap.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Missing OAuth consent handoff");
        }
        if (expectedConsentId == null || expectedConsentId.isBlank()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Missing consent id");
        }
        if (Utf8Text.hasInvalidOrHiddenCharacters(expectedConsentId) || new Utf8Text(expectedConsentId).hasOuterWhitespace()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Invalid consent id");
        }
        if (approvedBy != null && Utf8Text.hasInvalidOrHiddenCharacters(approvedBy)) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Invalid approver identifier");
        }
        if (requestedOwnerId != null && Utf8Text.hasInvalidOrHiddenCharacters(requestedOwnerId)) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Invalid owner identifier");
        }
        if (approve && snap.paused()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, PAUSED_MESSAGE);
        }
        String handoffHash = OAuthTokens.sha256Hex(rawHandoffCookie);
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        return tx.execute(_ -> executeConsentDecision(handoffHash, expectedConsentId, approve, requestedOwnerId, approvedBy, policy, now));
    }

    private ConsentDecisionResult executeConsentDecision(
        String handoffHash,
        String expectedConsentId,
        boolean approve,
        String requestedOwnerId,
        String approvedBy,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        AuthCodeRow row = repository.findAuthCodeByHandoffHash(handoffHash).orElse(null);
        if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, "Consent handoff expired or already used");
        }
        ClientRow client = repository.findClient(row.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Client is revoked");
        }
        if (!row.id().value().equals(expectedConsentId)) {
            return new ConsentDecisionResult.ConsentChanged();
        }
        boolean dcrRedirectAllowed = client.registrationKind() != OAuthRegistrationKind.DCR
            || uriPolicy.isAllowedDcrRedirect(row.redirectUri(), policy);
        if (!approve) {
            return denyHandoff(row, client, handoffHash, approvedBy, dcrRedirectAllowed, now);
        }
        if (!dcrRedirectAllowed) {
            LOG.warn("OAuth consent approval refused for DCR client {}: redirect_uri host '{}' is no longer on BRIDGE_OAUTH_DCR_REDIRECT_HOSTS",
                client.clientId().value(), safeHostOf(row.redirectUri()));
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI,
                "redirect_uri host is no longer allowed for dynamically registered clients");
        }
        return approveHandoff(row, client, handoffHash, requestedOwnerId, approvedBy, policy, now);
    }

    private ConsentDecisionResult denyHandoff(
        AuthCodeRow row,
        ClientRow client,
        String handoffHash,
        String approvedBy,
        boolean dcrRedirectAllowed,
        Instant now
    ) {
        if (repository.consumeHandoffDenied(handoffHash, now, approvedBy) != 1) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, MSG_HANDOFF_CONSUMED);
        }
        String note = "Owner " + approvedBy + " denied OAuth consent " + row.id().value()
            + (dcrRedirectAllowed ? "" : " (redirect suppressed: host no longer allowed)");
        appendConsentAudit(AuditAction.OAUTH_CONSENT_DENIED, client.clientId(), note);
        if (!dcrRedirectAllowed) {
            LOG.warn("OAuth consent denied locally for DCR client {}: redirect_uri host '{}' is no longer on BRIDGE_OAUTH_DCR_REDIRECT_HOSTS",
                client.clientId().value(), safeHostOf(row.redirectUri()));
            return new ConsentDecisionResult.DeniedLocally();
        }
        return new ConsentDecisionResult.Redirect(
            buildAccessDeniedRedirect(row.redirectUri(), row.clientState())
        );
    }

    private ConsentDecisionResult approveHandoff(
        AuthCodeRow row,
        ClientRow client,
        String handoffHash,
        String requestedOwnerId,
        String approvedBy,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        String resolvedOwner;
        if (requestedOwnerId == null || requestedOwnerId.isBlank()) {
            resolvedOwner = suggestOwnerId(client.clientId());
        } else {
            if (Utf8Text.hasInvalidOrHiddenCharacters(requestedOwnerId) || new Utf8Text(requestedOwnerId).hasOuterWhitespace()) {
                return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Invalid owner identifier");
            }
            resolvedOwner = requestedOwnerId;
        }
        OwnerId validatedOwner;
        try {
            validatedOwner = OAuthOwnerIdFormat.parse(resolvedOwner);
        } catch (IllegalArgumentException e) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, e.getMessage());
        }
        String rawCode = OAuthTokens.randomOpaqueToken(random, 32);
        String codeHash = OAuthTokens.sha256Hex(rawCode);
        int updated = repository.consumeHandoffAndIssueCode(
            handoffHash, now, codeHash, validatedOwner.value(), approvedBy, now.plus(policy.authCodeTtl())
        );
        if (updated != 1) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, MSG_HANDOFF_CONSUMED);
        }
        repository.markClientAuthorizedIfFirst(client.clientId(), now);
        String note = "Owner " + approvedBy + " approved OAuth consent " + row.id().value()
            + " as " + validatedOwner.value();
        appendConsentAudit(AuditAction.OAUTH_CONSENT_APPROVED, client.clientId(), note);
        return new ConsentDecisionResult.Redirect(buildCodeRedirect(row.redirectUri(), rawCode, row.clientState()));
    }

    private void appendConsentAudit(AuditAction action, OAuthClientId clientId, String note) {
        auditLog.append(new AuditEvent(action, new AuditSubject.OAuthSubject(clientId.value()), AuditActorKind.OWNER, null, AuditEvent.truncateNote(note)));
    }

    private String safeHostOf(String redirectUri) {
        try {
            return uriPolicy.hostOf(redirectUri);
        } catch (IllegalArgumentException e) {
            return "<invalid>";
        }
    }

    private static String suggestOwnerId(OAuthClientId clientId) {
        String stripped = clientId.value().substring(OAuthProtocolConstants.CLIENT_ID_PREFIX.length());
        String suffix = INVALID_OWNER_ID_CHARS.matcher(stripped.toLowerCase(Locale.ROOT)).replaceAll("-");
        if (suffix.isEmpty() || !Character.isLetterOrDigit(suffix.charAt(0))) {
            suffix = "c" + suffix;
        }
        if (suffix.length() > 62) {
            suffix = suffix.substring(0, 62);
        }
        return OAuthOwnerIdFormat.PREFIX + suffix;
    }

    private static String buildCodeRedirect(String redirectUri, String code, String state) {
        return appendQueryParams(redirectUri, "code", code, state);
    }

    private static String buildAccessDeniedRedirect(String redirectUri, String state) {
        return appendQueryParams(redirectUri, "error", OAuthProtocolConstants.ERROR_ACCESS_DENIED, state);
    }

    private static String appendQueryParams(String redirectUri, String key, String value, String state) {
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
            .append(sep).append(key).append('=').append(urlEncode(value));
        if (state != null && !state.isEmpty()) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private static String urlEncode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }
}
