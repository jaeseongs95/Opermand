-- Owner reconciliation evidence (stage 4 design B-10a, decision L-6).
-- ANSI types only; CASE checks avoid H2 2.4.240 IN(...) session-retention bugs.
-- Write-once alongside transitioning an UNKNOWN operation out of UNKNOWN; never updated or deleted.

CREATE TABLE operation_reconciliation (
    operation_id   CHAR(48)     NOT NULL,
    outcome        VARCHAR(9)   NOT NULL,
    evidence_kind  VARCHAR(15),
    confirmed_at   TIMESTAMP(6) NOT NULL,
    reconciled_by  VARCHAR(5)   NOT NULL,
    CONSTRAINT pk_operation_reconciliation PRIMARY KEY (operation_id),
    CONSTRAINT fk_operation_reconciliation_op FOREIGN KEY (operation_id) REFERENCES operation (id),
    CONSTRAINT ck_operation_reconciliation_outcome CHECK (CASE WHEN outcome = 'COMPLETED' THEN 1 WHEN outcome = 'FAILED' THEN 1 WHEN outcome = 'NEVER_RAN' THEN 1 ELSE 0 END = 1),
    CONSTRAINT ck_operation_reconciliation_ekind CHECK (
        (outcome = 'COMPLETED' AND evidence_kind = 'OWNER_CONFIRMED')
        OR (outcome <> 'COMPLETED' AND evidence_kind IS NULL)
    ),
    CONSTRAINT ck_operation_reconciliation_by CHECK (reconciled_by = 'OWNER')
);
