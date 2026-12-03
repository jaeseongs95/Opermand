-- Dynamic target server and SSH connection profile storage + audit_record extensions for target lifecycle events.
-- ANSI SQL statements only; uses CASE rather than IN(...) per NoInListInChecksTest.

CREATE TABLE managed_target_state (
    id         SMALLINT     NOT NULL,
    version    BIGINT       NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_managed_target_state PRIMARY KEY (id),
    CONSTRAINT ck_managed_target_state_id CHECK (id = 1),
    CONSTRAINT ck_managed_target_state_ver CHECK (version >= 1)
);

CREATE TABLE managed_profile (
    alias                VARCHAR(80)   NOT NULL,
    owner_target_id      VARCHAR(32),
    origin               VARCHAR(10)   NOT NULL,
    host                 VARCHAR(253)  NOT NULL,
    port                 INTEGER       NOT NULL,
    username             VARCHAR(256)  NOT NULL,
    trusted_host_key     VARCHAR(256),
    via_alias            VARCHAR(80),
    auth_method          VARCHAR(10)   NOT NULL,
    key_ref              VARCHAR(1024),
    keychain_entry       VARCHAR(256),
    workdir              VARCHAR(1024),
    access_mode          VARCHAR(10)   NOT NULL,
    tty_mode             VARCHAR(6)    NOT NULL,
    cert_flag            SMALLINT      NOT NULL,
    key_secret_id        CHAR(48),
    password_secret_id   CHAR(48),
    passphrase_secret_id CHAR(48),
    updated_at           TIMESTAMP(6)  NOT NULL,
    CONSTRAINT pk_managed_profile PRIMARY KEY (alias),
    CONSTRAINT ck_managed_profile_origin CHECK (
        CASE origin
            WHEN 'BOOTSTRAP' THEN 1
            WHEN 'MANAGED' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_profile_port CHECK (port >= 1 AND port <= 65535),
    CONSTRAINT ck_managed_profile_auth CHECK (
        CASE auth_method
            WHEN 'AGENT' THEN 1
            WHEN 'KEY' THEN 1
            WHEN 'PASSWORD' THEN 1
            WHEN 'KEYCHAIN' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_profile_access CHECK (
        CASE access_mode
            WHEN 'READ_ONLY' THEN 1
            WHEN 'READ_WRITE' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_profile_tty CHECK (
        CASE tty_mode
            WHEN 'TTY' THEN 1
            WHEN 'NO_TTY' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_profile_cert CHECK (
        CASE cert_flag
            WHEN 0 THEN 1
            WHEN 1 THEN 1
            ELSE 0
        END = 1
    )
);

CREATE INDEX idx_managed_profile_owner ON managed_profile (owner_target_id);

CREATE TABLE managed_target (
    id                     VARCHAR(32)   NOT NULL,
    display_name           VARCHAR(80)   NOT NULL,
    origin                 VARCHAR(10)   NOT NULL,
    read_profile           VARCHAR(80)   NOT NULL,
    write_profile          VARCHAR(80)   NOT NULL,
    credential_revision    VARCHAR(32)   NOT NULL,
    enabled_flag           SMALLINT      NOT NULL,
    os                     VARCHAR(8)    NOT NULL,
    posix_python           VARCHAR(1024),
    allowed_root           VARCHAR(1024),
    windows_workdir        VARCHAR(1024),
    windows_python         VARCHAR(1024),
    queue_capacity         INTEGER,
    max_concurrency        INTEGER,
    desktop_backend        VARCHAR(8)    NOT NULL,
    desktop_enabled        SMALLINT      NOT NULL,
    desktop_port           INTEGER,
    desktop_width          INTEGER,
    desktop_height         INTEGER,
    desktop_credential_ref VARCHAR(256),
    updated_at             TIMESTAMP(6)  NOT NULL,
    CONSTRAINT pk_managed_target PRIMARY KEY (id),
    CONSTRAINT fk_managed_target_read FOREIGN KEY (read_profile) REFERENCES managed_profile (alias),
    CONSTRAINT fk_managed_target_write FOREIGN KEY (write_profile) REFERENCES managed_profile (alias),
    CONSTRAINT ck_managed_target_profiles CHECK (read_profile <> write_profile),
    CONSTRAINT ck_managed_target_origin CHECK (
        CASE origin
            WHEN 'BOOTSTRAP' THEN 1
            WHEN 'MANAGED' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_target_enabled CHECK (
        CASE enabled_flag
            WHEN 0 THEN 1
            WHEN 1 THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_target_os CHECK (
        CASE os
            WHEN 'LINUX' THEN 1
            WHEN 'WINDOWS' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_target_qcap CHECK (queue_capacity IS NULL OR queue_capacity >= 1),
    CONSTRAINT ck_managed_target_mconc CHECK (max_concurrency IS NULL OR max_concurrency >= 1),
    CONSTRAINT ck_managed_target_desk_bk CHECK (
        CASE desktop_backend
            WHEN 'NONE' THEN 1
            WHEN 'RFB' THEN 1
            WHEN 'XVNC' THEN 1
            WHEN 'RDP' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_target_desk_en CHECK (
        CASE desktop_enabled
            WHEN 0 THEN 1
            WHEN 1 THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_managed_target_desk_port CHECK (desktop_port IS NULL OR (desktop_port >= 1 AND desktop_port <= 65535))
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
        ELSE 0
    END = 1
);

ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_subject_kind;
ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_subject_kind CHECK (
    CASE subject_kind
        WHEN 'OPERATION' THEN 1
        WHEN 'DEVICE' THEN 1
        WHEN 'TARGET' THEN 1
        WHEN 'NONE' THEN 1
        ELSE 0
    END = 1
);
