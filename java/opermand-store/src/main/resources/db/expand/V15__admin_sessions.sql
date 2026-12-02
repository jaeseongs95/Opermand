-- Token-theft-resilient persistent administrator sessions and configurable expiration policy.
-- Persists only SHA-256 token digests (never plaintext cookies), coarse client fingerprints,
-- and strict absolute family lifetimes supporting atomic single-use rotation and reuse detection.
-- ANSI SQL types only; CASE checks avoid H2 2.4.240 IN(...) session-retention bugs.

CREATE TABLE admin_session_policy (
    id          INTEGER      NOT NULL,
    ttl_minutes INTEGER      NOT NULL,
    updated_by  VARCHAR(300),
    updated_at  TIMESTAMP(6),
    CONSTRAINT pk_admin_session_policy PRIMARY KEY (id),
    CONSTRAINT ck_admin_sess_pol_id CHECK (id = 1),
    CONSTRAINT ck_admin_sess_pol_ttl CHECK (ttl_minutes >= 15 AND ttl_minutes <= 43200)
);

CREATE TABLE admin_session_family (
    family_id          VARCHAR(36)  NOT NULL,
    principal_subject  VARCHAR(300) NOT NULL,
    auth_mode          VARCHAR(16)  NOT NULL,
    config_fingerprint VARCHAR(64)  NOT NULL,
    csrf_token         VARCHAR(64)  NOT NULL,
    client_family      VARCHAR(64)  NOT NULL,
    client_hash        VARCHAR(64)  NOT NULL,
    created_at         TIMESTAMP(6) NOT NULL,
    last_seen_at       TIMESTAMP(6) NOT NULL,
    auth_time          TIMESTAMP(6) NOT NULL,
    expires_at         TIMESTAMP(6) NOT NULL,
    revoked_at         TIMESTAMP(6),
    revocation_reason  VARCHAR(32),
    CONSTRAINT pk_admin_session_family PRIMARY KEY (family_id),
    CONSTRAINT ck_admin_sess_mode CHECK (CASE WHEN auth_mode = 'token' THEN 1 WHEN auth_mode = 'oidc' THEN 1 ELSE 0 END = 1),
    CONSTRAINT ck_admin_sess_rev_reason CHECK (
        CASE
            WHEN revocation_reason IS NULL THEN 1
            WHEN revocation_reason = 'LOGOUT' THEN 1
            WHEN revocation_reason = 'REVOKED' THEN 1
            WHEN revocation_reason = 'REVOKED_ALL' THEN 1
            WHEN revocation_reason = 'REUSE_DETECTED' THEN 1
            WHEN revocation_reason = 'CLIENT_MISMATCH' THEN 1
            WHEN revocation_reason = 'CONFIG_CHANGED' THEN 1
            ELSE 0
        END = 1
    )
);
CREATE INDEX ix_admin_sess_fam_rev_exp ON admin_session_family (revoked_at, expires_at);

CREATE TABLE admin_session_token (
    token_hash VARCHAR(64)  NOT NULL,
    family_id  VARCHAR(36)  NOT NULL,
    issued_at  TIMESTAMP(6) NOT NULL,
    rotated_at TIMESTAMP(6),
    CONSTRAINT pk_admin_session_token PRIMARY KEY (token_hash)
);
CREATE INDEX ix_admin_sess_tok_fam ON admin_session_token (family_id);
