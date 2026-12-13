-- OAuth 2.1 consent audit actions and durable first-authorization tracking for dynamically registered clients.
-- ANSI SQL only; uses CASE ... WHEN (never IN(...)) and portable TIMESTAMP(6).

ALTER TABLE oauth_client ADD COLUMN first_authorized_at TIMESTAMP(6) NULL;

UPDATE oauth_client
SET first_authorized_at = created_at
WHERE first_authorized_at IS NULL
  AND (
      EXISTS (SELECT 1 FROM oauth_token_family f WHERE f.client_id = oauth_client.client_id)
      OR EXISTS (SELECT 1 FROM oauth_auth_code a WHERE a.client_id = oauth_client.client_id AND a.code_hash IS NOT NULL)
  );

ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_action;
ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_action CHECK (
    CASE action
        WHEN 'SUBMITTED' THEN 1
        WHEN 'DENIED' THEN 1
        WHEN 'EXECUTION_QUEUED' THEN 1
        WHEN 'APPROVED' THEN 1
        WHEN 'POLICY_EXECUTION_STARTED' THEN 1
        WHEN 'COMPLETED' THEN 1
        WHEN 'FAILED' THEN 1
        WHEN 'NOT_STORED' THEN 1
        WHEN 'CANCELLED' THEN 1
        WHEN 'UNKNOWN' THEN 1
        WHEN 'EXPIRED' THEN 1
        WHEN 'RECONCILED' THEN 1
        WHEN 'OPERATION_RECONCILED' THEN 1
        WHEN 'DEVICE_TOKEN_ISSUED' THEN 1
        WHEN 'DEVICE_TOKEN_REVOKED' THEN 1
        WHEN 'FILES_STAT' THEN 1
        WHEN 'TARGET_ATTACHED' THEN 1
        WHEN 'TARGET_UPDATED' THEN 1
        WHEN 'TARGET_DETACHED' THEN 1
        WHEN 'OAUTH_CLIENT_ADDED' THEN 1
        WHEN 'OAUTH_CLIENT_EDITED' THEN 1
        WHEN 'OAUTH_CLIENT_REVOKED' THEN 1
        WHEN 'OAUTH_GRANT_ISSUED' THEN 1
        WHEN 'OAUTH_GRANT_REVOKED' THEN 1
        WHEN 'OAUTH_KEY_RETIRED' THEN 1
        WHEN 'OAUTH_KEY_FORCE_RETIRED' THEN 1
        WHEN 'OAUTH_POLICY_UPDATED' THEN 1
        WHEN 'OAUTH_STATE_CHANGED' THEN 1
        WHEN 'OAUTH_ALL_GRANTS_REVOKED' THEN 1
        WHEN 'OAUTH_PENDING_CONSENTS_CLEARED' THEN 1
        WHEN 'OAUTH_UNUSED_DCR_CLEANED' THEN 1
        WHEN 'OAUTH_CONSENT_APPROVED' THEN 1
        WHEN 'OAUTH_CONSENT_DENIED' THEN 1
        ELSE 0
    END = 1
);
