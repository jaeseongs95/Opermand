-- Persistent desktop lease table (stage 4 design B-13, S4-MC-06, S4-MC-07, S4-MC-11, S4-MC-12).
-- ANSI types only; CASE checks avoid H2 2.4.240 IN(...) session-retention bugs.

CREATE TABLE desktop_lease (
    session_id      CHAR(36)     NOT NULL,
    operation_key   VARCHAR(128) NOT NULL,
    owner_id        VARCHAR(128) NOT NULL,
    input_digest    CHAR(64)     NOT NULL,
    target_id       VARCHAR(32)  NOT NULL,
    target_revision CHAR(64)     NOT NULL,
    backend         VARCHAR(4)   NOT NULL,
    epoch           BIGINT       NOT NULL,
    state           VARCHAR(7)   NOT NULL,
    opened_at       TIMESTAMP(6) NOT NULL,
    expires_at      TIMESTAMP(6) NOT NULL,
    closed_at       TIMESTAMP(6) NULL,
    version         BIGINT       NOT NULL,
    CONSTRAINT pk_desktop_lease PRIMARY KEY (session_id),
    CONSTRAINT uq_desktop_lease_operation_key UNIQUE (operation_key),
    CONSTRAINT ck_desktop_lease_backend CHECK (CASE WHEN backend = 'XVNC' THEN 1 WHEN backend = 'RDP' THEN 1 WHEN backend = 'RFB' THEN 1 ELSE 0 END = 1),
    CONSTRAINT ck_desktop_lease_state CHECK (CASE WHEN state = 'OPEN' THEN 1 WHEN state = 'CLOSED' THEN 1 WHEN state = 'EXPIRED' THEN 1 ELSE 0 END = 1),
    CONSTRAINT ck_desktop_lease_epoch CHECK (epoch >= 1),
    CONSTRAINT ck_desktop_lease_version CHECK (version >= 1)
);
CREATE INDEX ix_desktop_lease_state_expiry ON desktop_lease (state, expires_at);
