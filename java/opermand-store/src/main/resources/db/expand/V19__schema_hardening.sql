-- Schema hardening for persistence durability, hot-path indexing, and session token integrity.
-- ANSI SQL only; uses CASE ... WHEN (never IN(...)) and CHAR_LENGTH per ProductScriptsTest and NoInListInChecksTest.

ALTER TABLE maintenance_reservation ADD COLUMN owner_id VARCHAR(128);
ALTER TABLE maintenance_reservation ADD COLUMN baseline_captured_at TIMESTAMP(6);
ALTER TABLE maintenance_reservation ADD COLUMN baseline_counts_json VARCHAR(1024);

CREATE INDEX ix_audit_refusal_streak_first_at ON audit_refusal_streak (first_at, source_key);
CREATE INDEX ix_operation_target_started ON operation (target_id, started_at);
CREATE INDEX ix_operation_slot_op ON operation_slot (operation_id);
CREATE INDEX ix_command_output_exec ON command_output (execution_id);
CREATE INDEX ix_managed_target_read_profile ON managed_target (read_profile);
CREATE INDEX ix_managed_target_write_profile ON managed_target (write_profile);
CREATE INDEX ix_managed_profile_via ON managed_profile (via_alias);
CREATE INDEX ix_desktop_lease_target_state ON desktop_lease (target_id, state);

DELETE FROM admin_session_token
WHERE NOT EXISTS (
    SELECT 1
    FROM admin_session_family f
    WHERE f.family_id = admin_session_token.family_id
);

ALTER TABLE admin_session_token
    ADD CONSTRAINT fk_admin_sess_tok_fam FOREIGN KEY (family_id) REFERENCES admin_session_family (family_id);
