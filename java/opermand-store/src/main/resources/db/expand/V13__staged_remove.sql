-- Idempotent files remove ledger (stage 4 design B-14, S4-MC-13).
-- ANSI types only; CASE checks avoid H2 2.4.240 IN(...) session-retention bugs.

CREATE TABLE staged_remove (
    artifact_id   CHAR(48)     NOT NULL,
    operation_key VARCHAR(128) NOT NULL,
    input_digest  CHAR(64)     NOT NULL,
    state         VARCHAR(8)   NOT NULL,
    settled_at    TIMESTAMP(6),
    CONSTRAINT pk_staged_remove PRIMARY KEY (artifact_id, operation_key),
    CONSTRAINT fk_staged_remove FOREIGN KEY (artifact_id) REFERENCES artifact (id),
    CONSTRAINT ck_staged_remove_state CHECK (CASE WHEN state = 'RESERVED' THEN 1 WHEN state = 'SETTLED' THEN 1 ELSE 0 END = 1)
);
