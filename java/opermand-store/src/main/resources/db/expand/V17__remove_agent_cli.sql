-- Removes Agent CLI persistence: drops agent_cli_request, deletes legacy AGENT_CLI operations and child rows,
-- clears legacy reason/stage values on surviving rows, and tightens the V1 CHECK constraints.
-- ANSI SQL statements only; uses CASE rather than IN(...) per NoInListInChecksTest.

DROP TABLE agent_cli_request;

DELETE FROM command_output_page
WHERE EXISTS (
    SELECT 1
    FROM command_output co
    JOIN operation o ON o.id = co.execution_id
    WHERE co.id = command_output_page.output_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM command_output_format
WHERE EXISTS (
    SELECT 1
    FROM command_output co
    JOIN operation o ON o.id = co.execution_id
    WHERE co.id = command_output_format.output_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM command_output
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = command_output.execution_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_reconciliation
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_reconciliation.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_execution_timeline
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_execution_timeline.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_event
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_event.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_command
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_command.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_source
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_source.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_upload
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_upload.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_download
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_download.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_decision
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_decision.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_result
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_result.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_slot
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_slot.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation_fence
WHERE EXISTS (
    SELECT 1
    FROM operation o
    WHERE o.id = operation_fence.operation_id
      AND o.kind = 'AGENT_CLI'
);

DELETE FROM operation WHERE kind = 'AGENT_CLI';

UPDATE operation SET input_digest = NULL WHERE input_digest IS NOT NULL;
UPDATE operation_decision SET reason_code = 'NO_MATCHING_RULE' WHERE reason_code = 'AGENT_CLI_REVIEW';
UPDATE operation_result SET dispatch_stage = 'UNKNOWN' WHERE dispatch_stage = 'CLI_GUARD';
UPDATE operation_result SET dispatch_reason = 'UNKNOWN' WHERE dispatch_reason = 'PLAN_EXPIRED';

ALTER TABLE operation DROP CONSTRAINT ck_operation_kind;
ALTER TABLE operation ADD CONSTRAINT ck_operation_kind CHECK (CASE WHEN kind = 'COMMAND' THEN 1 WHEN kind = 'SOURCE' THEN 1 WHEN kind = 'UPLOAD' THEN 1 WHEN kind = 'DOWNLOAD' THEN 1 ELSE 0 END = 1);

ALTER TABLE operation DROP CONSTRAINT ck_operation_input_digest;
ALTER TABLE operation ADD CONSTRAINT ck_operation_input_digest CHECK (input_digest IS NULL);

ALTER TABLE operation_decision DROP CONSTRAINT ck_operation_decision_reason;
ALTER TABLE operation_decision ADD CONSTRAINT ck_operation_decision_reason CHECK (CASE WHEN reason_code = 'POLICY_DENIED' THEN 1 WHEN reason_code = 'TEST_SERVER_BYPASS' THEN 1 WHEN reason_code = 'SOURCE_EXECUTION_NOT_ENABLED' THEN 1 WHEN reason_code = 'SOURCE_PRIVILEGE_POLICY_REVIEW' THEN 1 WHEN reason_code = 'SOURCE_COMMAND_POLICY_REVIEW' THEN 1 WHEN reason_code = 'SUDO_NOT_ENABLED' THEN 1 WHEN reason_code = 'COMMAND_SET' THEN 1 WHEN reason_code = 'READ_ONLY' THEN 1 WHEN reason_code = 'AUTOMATIC_UPLOAD' THEN 1 WHEN reason_code = 'AUTOMATIC_DOWNLOAD' THEN 1 WHEN reason_code = 'NO_MATCHING_RULE' THEN 1 ELSE 0 END = 1);

ALTER TABLE operation_result DROP CONSTRAINT ck_operation_result_dreason;
ALTER TABLE operation_result ADD CONSTRAINT ck_operation_result_dreason CHECK (CASE WHEN dispatch_reason IS NULL THEN 1 WHEN dispatch_reason = 'UNKNOWN' THEN 1 WHEN dispatch_reason = 'MAINTENANCE' THEN 1 WHEN dispatch_reason = 'REQUEST_STATE' THEN 1 WHEN dispatch_reason = 'AUTHORITY' THEN 1 WHEN dispatch_reason = 'INVALID_COMMAND' THEN 1 WHEN dispatch_reason = 'PRIVATE_PLAN' THEN 1 WHEN dispatch_reason = 'TARGET_CHANGED' THEN 1 WHEN dispatch_reason = 'POLICY_CHANGED' THEN 1 WHEN dispatch_reason = 'POLICY_DENIED' THEN 1 WHEN dispatch_reason = 'BUSY' THEN 1 WHEN dispatch_reason = 'QUEUE_FULL' THEN 1 WHEN dispatch_reason = 'CLAIM_FAILED' THEN 1 WHEN dispatch_reason = 'AUDIT_FAILED' THEN 1 WHEN dispatch_reason = 'PERSISTENCE_FAILED' THEN 1 WHEN dispatch_reason = 'CAPABILITY_UNSUPPORTED' THEN 1 WHEN dispatch_reason = 'INVALID_INPUT' THEN 1 ELSE 0 END = 1);

ALTER TABLE operation_result DROP CONSTRAINT ck_operation_result_dstage;
ALTER TABLE operation_result ADD CONSTRAINT ck_operation_result_dstage CHECK (CASE WHEN dispatch_stage IS NULL THEN 1 WHEN dispatch_stage = 'UNKNOWN' THEN 1 WHEN dispatch_stage = 'MAINTENANCE' THEN 1 WHEN dispatch_stage = 'REQUEST_STATE' THEN 1 WHEN dispatch_stage = 'AUTHORITY' THEN 1 WHEN dispatch_stage = 'COMMAND_VALIDATION' THEN 1 WHEN dispatch_stage = 'COMMAND_GUARD' THEN 1 WHEN dispatch_stage = 'FILE_GUARD' THEN 1 WHEN dispatch_stage = 'SOURCE_PLAN' THEN 1 WHEN dispatch_stage = 'TARGET_GUARD' THEN 1 WHEN dispatch_stage = 'POLICY_GUARD' THEN 1 WHEN dispatch_stage = 'BUSY_CHECK' THEN 1 WHEN dispatch_stage = 'EXECUTION_QUEUE' THEN 1 WHEN dispatch_stage = 'EXECUTION_CLAIM' THEN 1 WHEN dispatch_stage = 'DECISION_PERSISTENCE' THEN 1 WHEN dispatch_stage = 'DECISION_AUDIT' THEN 1 WHEN dispatch_stage = 'START_AUDIT' THEN 1 WHEN dispatch_stage = 'START_PERSISTENCE' THEN 1 ELSE 0 END = 1);
