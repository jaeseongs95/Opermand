package io.github.jaeseongs95.opermand.app.audit;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonValue;

/** What an audit record records; each constant declares its wire value and required {@link AuditSubjectKind} (stage 4 design B-12). */
public enum AuditAction {
    SUBMITTED("submitted", AuditSubjectKind.OPERATION),
    DENIED("denied", AuditSubjectKind.OPERATION),
    EXECUTION_QUEUED("execution-queued", AuditSubjectKind.OPERATION),
    /** The owner's operation is about to cross to the target (2.x approval-queue.mjs:256, an owner start). */
    APPROVED("approved", AuditSubjectKind.OPERATION),
    /** An operation started by the server's policy is about to cross to the target (2.x approval-queue.mjs:256). */
    POLICY_EXECUTION_STARTED("policy-execution-started", AuditSubjectKind.OPERATION),
    /** The final audit of an operation: 2.x wrote the state name as the action (approval-queue.mjs:228). */
    COMPLETED("completed", AuditSubjectKind.OPERATION),
    FAILED("failed", AuditSubjectKind.OPERATION),
    /** The audit lines of a new operation were written but its row was not stored: ends those lines. The journal is the record of an operation. */
    NOT_STORED("not-stored", AuditSubjectKind.OPERATION),
    CANCELLED("cancelled", AuditSubjectKind.OPERATION),
    UNKNOWN("unknown", AuditSubjectKind.OPERATION),
    EXPIRED("expired", AuditSubjectKind.OPERATION),
    /** The owner compared the target with an unknown operation and settled it; the note names the evidence and the state it gave. */
    RECONCILED("reconciled", AuditSubjectKind.OPERATION),
    /** Stage 4 owner reconciliation event (stage 4 design B-10 / B-12). */
    OPERATION_RECONCILED("operation-reconciled", AuditSubjectKind.OPERATION),
    /** A new device token was issued by the owner (stage 4 design B-2 / B-12). */
    DEVICE_TOKEN_ISSUED("device-token-issued", AuditSubjectKind.DEVICE),
    /** A device token was revoked by the owner (stage 4 design B-2 / B-12). */
    DEVICE_TOKEN_REVOKED("device-token-revoked", AuditSubjectKind.DEVICE),
    /** A {@code files stat} read recorded with its caller {@code operationKey} as correlation key (stage 4 design B-12 / B-14). */
    FILES_STAT("files-stat", AuditSubjectKind.NONE),
    /** A target server was attached dynamically via admin management. */
    TARGET_ATTACHED("target-attached", AuditSubjectKind.TARGET),
    /** A target server configuration or status was updated dynamically via admin management. */
    TARGET_UPDATED("target-updated", AuditSubjectKind.TARGET),
    /** A target server was detached dynamically via admin management. */
    TARGET_DETACHED("target-detached", AuditSubjectKind.TARGET),
    /** An OAuth 2.1 client was registered (manually or via DCR). */
    OAUTH_CLIENT_ADDED("oauth-client-added", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 manual client was updated by the owner. */
    OAUTH_CLIENT_EDITED("oauth-client-edited", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 client was revoked by the owner. */
    OAUTH_CLIENT_REVOKED("oauth-client-revoked", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 token grant was issued. */
    OAUTH_GRANT_ISSUED("oauth-grant-issued", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 token family/grant was revoked. */
    OAUTH_GRANT_REVOKED("oauth-grant-revoked", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 signing key entered graceful retirement (VERIFY_ONLY). */
    OAUTH_KEY_RETIRED("oauth-key-retired", AuditSubjectKind.OAUTH),
    /** An OAuth 2.1 signing key was immediately force-retired (RETIRED). */
    OAUTH_KEY_FORCE_RETIRED("oauth-key-force-retired", AuditSubjectKind.OAUTH),
    /** OAuth 2.1 runtime policy (TTLs, DCR limits, prune retention) was updated by the owner. */
    OAUTH_POLICY_UPDATED("oauth-policy-updated", AuditSubjectKind.OAUTH),
    /** The OAuth operating state (OFF/PAUSED/ON) or its addresses were changed by the owner. */
    OAUTH_STATE_CHANGED("oauth-state-changed", AuditSubjectKind.OAUTH),
    /** The owner disconnected every OAuth connection at once, with a reason. */
    OAUTH_ALL_GRANTS_REVOKED("oauth-all-grants-revoked", AuditSubjectKind.OAUTH),
    /** The owner cleared every pending OAuth consent. */
    OAUTH_PENDING_CONSENTS_CLEARED("oauth-pending-consents-cleared", AuditSubjectKind.OAUTH),
    /** The owner revoked dynamically registered clients that were never used. */
    OAUTH_UNUSED_DCR_CLEANED("oauth-unused-dcr-cleaned", AuditSubjectKind.OAUTH),
    /** The owner approved a pending OAuth 2.1 consent request. */
    OAUTH_CONSENT_APPROVED("oauth-consent-approved", AuditSubjectKind.OAUTH),
    /** The owner denied a pending OAuth 2.1 consent request. */
    OAUTH_CONSENT_DENIED("oauth-consent-denied", AuditSubjectKind.OAUTH);

    private final String wire;
    private final AuditSubjectKind subjectKind;

    AuditAction(String wire, AuditSubjectKind subjectKind) {
        this.wire = Objects.requireNonNull(wire, "wire");
        this.subjectKind = Objects.requireNonNull(subjectKind, "subjectKind");
    }

    @JsonValue
    public String wire() {
        return wire;
    }

    public AuditSubjectKind subjectKind() {
        return subjectKind;
    }
}
