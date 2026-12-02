-- Adds 'EXPIRED' to ck_admin_sess_rev_reason on admin_session_family (matching AdminSessionRevocationReason).
-- Uses CASE rather than IN(...) for H2 2.4.240 session-retention safety (NoInListInChecksTest).

ALTER TABLE admin_session_family DROP CONSTRAINT ck_admin_sess_rev_reason;
ALTER TABLE admin_session_family ADD CONSTRAINT ck_admin_sess_rev_reason CHECK (
    CASE
        WHEN revocation_reason IS NULL THEN 1
        WHEN revocation_reason = 'LOGOUT' THEN 1
        WHEN revocation_reason = 'REVOKED' THEN 1
        WHEN revocation_reason = 'REVOKED_ALL' THEN 1
        WHEN revocation_reason = 'REUSE_DETECTED' THEN 1
        WHEN revocation_reason = 'CLIENT_MISMATCH' THEN 1
        WHEN revocation_reason = 'CONFIG_CHANGED' THEN 1
        WHEN revocation_reason = 'EXPIRED' THEN 1
        ELSE 0
    END = 1
);
