-- Stage 4 U2 (B-12): append-only audit_record table and aggregated pre-auth refusal streak table.
-- Replaces the 2.x JSONL audit file (SSH_PORTAL-D-0115, D-0120). No foreign keys, no LOB columns, ANSI SQL only.
-- Uses CASE ... WHEN (never IN (...)) to avoid H2 2.4.240's closed-connection CHECK evaluation bug (NoInListInChecksTest).

CREATE TABLE audit_record (
    id              CHAR(48)     NOT NULL,
    occurred_at     TIMESTAMP(6) NOT NULL,
    action          VARCHAR(32)  NOT NULL,
    subject_kind    VARCHAR(9)   NOT NULL,
    subject_id      VARCHAR(48),
    correlation_key VARCHAR(128),
    actor_kind      VARCHAR(6)   NOT NULL,
    note            VARCHAR(512) NOT NULL,
    CONSTRAINT pk_audit_record PRIMARY KEY (id),
    CONSTRAINT ck_audit_record_action CHECK (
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
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_audit_record_subject_kind CHECK (
        CASE subject_kind
            WHEN 'OPERATION' THEN 1
            WHEN 'DEVICE' THEN 1
            WHEN 'NONE' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_audit_record_subject_id CHECK (
        CASE
            WHEN subject_kind = 'NONE' THEN CASE WHEN subject_id IS NULL THEN 1 ELSE 0 END
            ELSE CASE WHEN subject_id IS NOT NULL AND CHAR_LENGTH(subject_id) >= 1 THEN 1 ELSE 0 END
        END = 1
    ),
    CONSTRAINT ck_audit_record_actor_kind CHECK (
        CASE actor_kind
            WHEN 'OWNER' THEN 1
            WHEN 'DEVICE' THEN 1
            WHEN 'SYSTEM' THEN 1
            ELSE 0
        END = 1
    )
);

CREATE INDEX idx_audit_record_occurred ON audit_record (occurred_at, id);
CREATE INDEX idx_audit_record_subject  ON audit_record (subject_kind, subject_id);

CREATE TABLE audit_refusal_streak (
    kind          VARCHAR(20)  NOT NULL,
    source_key    VARCHAR(64)  NOT NULL,
    subject_key   VARCHAR(255) NOT NULL,
    streak_no     BIGINT       NOT NULL,
    attempt_count BIGINT       NOT NULL,
    first_at      TIMESTAMP(6) NOT NULL,
    last_at       TIMESTAMP(6) NOT NULL,
    state         VARCHAR(4)   NOT NULL,
    open_flag     SMALLINT,
    CONSTRAINT pk_audit_refusal_streak PRIMARY KEY (kind, source_key, subject_key, streak_no),
    CONSTRAINT uq_audit_streak_one_open UNIQUE (kind, source_key, subject_key, open_flag),
    CONSTRAINT ck_audit_streak_kind CHECK (
        CASE kind
            WHEN 'ADMIN_LOGIN_REFUSED' THEN 1
            WHEN 'DEVICE_TOKEN_REFUSED' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_audit_streak_no CHECK (streak_no >= 1),
    CONSTRAINT ck_audit_streak_count CHECK (attempt_count >= 1),
    CONSTRAINT ck_audit_streak_times CHECK (first_at <= last_at),
    CONSTRAINT ck_audit_streak_state CHECK (
        CASE state
            WHEN 'OPEN' THEN 1
            WHEN 'DONE' THEN 1
            ELSE 0
        END = 1
    ),
    CONSTRAINT ck_audit_streak_open_flag CHECK (
        CASE state
            WHEN 'OPEN' THEN CASE WHEN open_flag = 1 THEN 1 ELSE 0 END
            ELSE CASE WHEN open_flag IS NULL THEN 1 ELSE 0 END
        END = 1
    )
);

CREATE INDEX idx_audit_streak_open ON audit_refusal_streak (kind, source_key, state, last_at);
