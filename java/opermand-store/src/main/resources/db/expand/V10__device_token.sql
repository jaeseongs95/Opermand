-- Stage 4 U4 (B-2): append-only scoped device token table and revocation table.
-- Stores only the 64-hex SHA-256 digest of the token secret; raw secrets are never persisted (S4-DT-08).
-- ANSI SQL only; uses CASE ... WHEN in CHECK constraints (NoInListInChecksTest).

CREATE TABLE device_token (
    id            VARCHAR(22)  NOT NULL,
    name          VARCHAR(128) NOT NULL,
    secret_sha256 CHAR(64)     NOT NULL,
    created_at    TIMESTAMP(6) NOT NULL,
    created_by    VARCHAR(128) NOT NULL,
    CONSTRAINT pk_device_token PRIMARY KEY (id),
    CONSTRAINT ck_device_token_id CHECK (CHAR_LENGTH(id) = 22),
    CONSTRAINT ck_device_token_name CHECK (CHAR_LENGTH(name) >= 1),
    CONSTRAINT ck_device_token_digest CHECK (CHAR_LENGTH(secret_sha256) = 64),
    CONSTRAINT ck_device_token_created_by CHECK (CHAR_LENGTH(created_by) >= 1)
);

CREATE INDEX idx_device_token_created ON device_token (created_at, id);

CREATE TABLE device_token_revocation (
    token_id   VARCHAR(22)  NOT NULL,
    revoked_at TIMESTAMP(6) NOT NULL,
    revoked_by VARCHAR(128) NOT NULL,
    CONSTRAINT pk_device_token_revocation PRIMARY KEY (token_id),
    CONSTRAINT fk_device_token_revocation FOREIGN KEY (token_id) REFERENCES device_token (id),
    CONSTRAINT ck_device_token_revoked_by CHECK (CHAR_LENGTH(revoked_by) >= 1)
);
