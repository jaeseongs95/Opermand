-- Append-only execution timeline table (defect SSH_PORTAL-D-0098).
-- Replaces in-place updates on operation_result timeline columns with write-once phase rows.
-- ANSI types only; CASE checks avoid H2 2.4.240 IN(...) session-retention bugs.

CREATE TABLE operation_execution_timeline (
    operation_id CHAR(48)     NOT NULL,
    phase        VARCHAR(12)  NOT NULL,
    occurred_at  TIMESTAMP(6) NOT NULL,
    CONSTRAINT pk_operation_execution_timeline PRIMARY KEY (operation_id, phase),
    CONSTRAINT fk_operation_exec_timeline_op FOREIGN KEY (operation_id) REFERENCES operation (id),
    CONSTRAINT ck_operation_exec_timeline_phase CHECK (CASE WHEN phase = 'CONNECTED' THEN 1 WHEN phase = 'REQUEST_SENT' THEN 1 WHEN phase = 'CLOSED' THEN 1 ELSE 0 END = 1)
);
