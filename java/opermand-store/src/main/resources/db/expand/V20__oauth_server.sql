-- Opermand built-in OAuth 2.1 remote MCP client authorization & resource server schema.
-- ANSI SQL portable across all 7 supported DBMSs: no IDENTITY/SEQUENCE, CASE..WHEN CHECKs, CHAR_LENGTH, UTC TIMESTAMP(6), VARCHAR only.

CREATE TABLE oauth_signing_key (
    key_id              VARCHAR(32)   NOT NULL,
    public_key          VARCHAR(128)  NOT NULL,
    key_state           VARCHAR(16)   NOT NULL,
    active_flag         SMALLINT,
    created_at          TIMESTAMP(6)  NOT NULL,
    retire_requested_at TIMESTAMP(6),
    retired_at          TIMESTAMP(6),
    CONSTRAINT pk_oauth_signing_key PRIMARY KEY (key_id),
    CONSTRAINT uq_oauth_skey_one_active UNIQUE (active_flag),
    CONSTRAINT ck_oauth_skey_id_len CHECK (CHAR_LENGTH(key_id) >= 4),
    CONSTRAINT ck_oauth_skey_pub_len CHECK (CHAR_LENGTH(public_key) >= 16),
    CONSTRAINT ck_oauth_skey_state CHECK (
        CASE key_state
            WHEN 'ACTIVE' THEN 1
            WHEN 'VERIFY_ONLY' THEN 1
            WHEN 'RETIRED' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_oauth_skey_active_flag CHECK (
        CASE
            WHEN key_state = 'ACTIVE' AND active_flag = 1 THEN 1
            WHEN key_state <> 'ACTIVE' AND active_flag IS NULL THEN 1
            ELSE 0
        END = 1
    )
);

CREATE TABLE oauth_client (
    client_id          VARCHAR(48)   NOT NULL,
    secret_hash        VARCHAR(64),
    client_name        VARCHAR(200)  NOT NULL,
    redirect_uris_json VARCHAR(4000) NOT NULL,
    reg_kind           VARCHAR(16)   NOT NULL,
    auth_method        VARCHAR(32)   NOT NULL,
    created_at         TIMESTAMP(6)  NOT NULL,
    created_by         VARCHAR(300)  NOT NULL,
    revoked_at         TIMESTAMP(6),
    revoked_by         VARCHAR(300),
    CONSTRAINT pk_oauth_client PRIMARY KEY (client_id),
    CONSTRAINT ck_oauth_client_id_len CHECK (CHAR_LENGTH(client_id) >= 11),
    CONSTRAINT ck_oauth_client_name_len CHECK (CHAR_LENGTH(client_name) >= 1),
    CONSTRAINT ck_oauth_client_reg_kind CHECK (
        CASE reg_kind
            WHEN 'DCR' THEN 1
            WHEN 'MANUAL' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_oauth_client_auth_method CHECK (
        CASE auth_method
            WHEN 'NONE' THEN 1
            WHEN 'CLIENT_SECRET_POST' THEN 1
            WHEN 'CLIENT_SECRET_BASIC' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_oauth_client_secret_req CHECK (
        CASE
            WHEN auth_method = 'NONE' AND secret_hash IS NULL THEN 1
            WHEN auth_method <> 'NONE' AND secret_hash IS NOT NULL AND CHAR_LENGTH(secret_hash) = 64 THEN 1
            ELSE 0
        END = 1
    )
);

CREATE INDEX ix_oauth_client_reg_created ON oauth_client (reg_kind, created_at);

CREATE TABLE oauth_auth_code (
    id                 VARCHAR(36)   NOT NULL,
    handoff_hash       VARCHAR(64),
    code_hash          VARCHAR(64),
    client_id          VARCHAR(48)   NOT NULL,
    owner_id           VARCHAR(200),
    approved_by        VARCHAR(300),
    redirect_uri       VARCHAR(2000) NOT NULL,
    client_state       VARCHAR(1000),
    code_challenge     VARCHAR(128)  NOT NULL,
    resource_uri       VARCHAR(1000) NOT NULL,
    granted_scopes     VARCHAR(500)  NOT NULL,
    issued_at          TIMESTAMP(6)  NOT NULL,
    handoff_expires_at TIMESTAMP(6)  NOT NULL,
    handed_off_at      TIMESTAMP(6),
    expires_at         TIMESTAMP(6),
    consumed_at        TIMESTAMP(6),
    family_id          VARCHAR(36),
    CONSTRAINT pk_oauth_auth_code PRIMARY KEY (id),
    CONSTRAINT fk_oauth_acode_client FOREIGN KEY (client_id) REFERENCES oauth_client (client_id),
    CONSTRAINT uq_oauth_acode_handoff UNIQUE (handoff_hash),
    CONSTRAINT uq_oauth_acode_code UNIQUE (code_hash),
    CONSTRAINT ck_oauth_acode_id_len CHECK (CHAR_LENGTH(id) = 36),
    CONSTRAINT ck_oauth_acode_hoff_len CHECK (handoff_hash IS NULL OR CHAR_LENGTH(handoff_hash) = 64),
    CONSTRAINT ck_oauth_acode_code_len CHECK (code_hash IS NULL OR CHAR_LENGTH(code_hash) = 64)
);

CREATE INDEX ix_oauth_acode_client ON oauth_auth_code (client_id);
CREATE INDEX ix_oauth_acode_exp ON oauth_auth_code (expires_at);
CREATE INDEX ix_oauth_acode_hoff_exp ON oauth_auth_code (handoff_expires_at);

CREATE TABLE oauth_token_family (
    family_id         VARCHAR(36)   NOT NULL,
    client_id         VARCHAR(48)   NOT NULL,
    owner_id          VARCHAR(200)  NOT NULL,
    resource_uri      VARCHAR(1000) NOT NULL,
    granted_scopes    VARCHAR(500)  NOT NULL,
    approved_by       VARCHAR(300)  NOT NULL,
    created_at        TIMESTAMP(6)  NOT NULL,
    refreshed_at      TIMESTAMP(6),
    expires_at        TIMESTAMP(6)  NOT NULL,
    revoked_at        TIMESTAMP(6),
    revoked_by        VARCHAR(300),
    revocation_reason VARCHAR(32),
    CONSTRAINT pk_oauth_token_family PRIMARY KEY (family_id),
    CONSTRAINT fk_oauth_tfam_client FOREIGN KEY (client_id) REFERENCES oauth_client (client_id),
    CONSTRAINT ck_oauth_tfam_id_len CHECK (CHAR_LENGTH(family_id) = 36),
    CONSTRAINT ck_oauth_tfam_rev_reason CHECK (
        revocation_reason IS NULL OR CASE revocation_reason
            WHEN 'OWNER_REVOKED' THEN 1
            WHEN 'CLIENT_REVOKED' THEN 1
            WHEN 'TOKEN_REVOKED' THEN 1
            WHEN 'REUSE_DETECTED' THEN 1
            WHEN 'CODE_REPLAY' THEN 1
            ELSE 0
        END = 1
    )
);

CREATE INDEX ix_oauth_tfam_client ON oauth_token_family (client_id);
CREATE INDEX ix_oauth_tfam_rev_exp ON oauth_token_family (revoked_at, expires_at);

CREATE TABLE oauth_refresh_token (
    token_hash VARCHAR(64)  NOT NULL,
    family_id  VARCHAR(36)  NOT NULL,
    issued_at  TIMESTAMP(6) NOT NULL,
    rotated_at TIMESTAMP(6),
    CONSTRAINT pk_oauth_refresh_token PRIMARY KEY (token_hash),
    CONSTRAINT fk_oauth_rtok_family FOREIGN KEY (family_id) REFERENCES oauth_token_family (family_id),
    CONSTRAINT ck_oauth_rtok_hash_len CHECK (CHAR_LENGTH(token_hash) = 64)
);

CREATE INDEX ix_oauth_rtok_family ON oauth_refresh_token (family_id);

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
        ELSE 0
    END = 1
);

ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_subject_kind;
ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_subject_kind CHECK (
    CASE subject_kind
        WHEN 'OPERATION' THEN 1
        WHEN 'DEVICE' THEN 1
        WHEN 'TARGET' THEN 1
        WHEN 'OAUTH' THEN 1
        WHEN 'NONE' THEN 1
        ELSE 0
    END = 1
);
