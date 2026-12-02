package io.github.jaeseongs95.opermand.app.session;

/**
 * Exhaustive revocation reasons for persisted {@code admin_session_family} rows.
 * Must stay 1:1 with the database {@code ck_admin_sess_rev_reason} CHECK constraint.
 */
public enum AdminSessionRevocationReason {
    LOGOUT,
    REVOKED,
    REVOKED_ALL,
    REUSE_DETECTED,
    CLIENT_MISMATCH,
    CONFIG_CHANGED,
    EXPIRED;

    /** Wire/database literal stored in {@code admin_session_family.revocation_reason}. */
    public String wire() {
        return name();
    }
}
