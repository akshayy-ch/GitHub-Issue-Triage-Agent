CREATE TABLE action_executions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    proposal_id UUID NOT NULL,
    action_type VARCHAR(20) NOT NULL,
    execution_key VARCHAR(120) NOT NULL,
    payload_json JSONB NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 4,
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_version BIGINT NOT NULL DEFAULT 0,
    locked_by VARCHAR(100),
    locked_until TIMESTAMPTZ,
    last_heartbeat_at TIMESTAMPTZ,
    external_ref TEXT,
    last_error TEXT,
    error_class VARCHAR(20),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_exec_proposal FOREIGN KEY (proposal_id) REFERENCES proposed_actions (id),
    CONSTRAINT uq_exec_key UNIQUE (execution_key),
    CONSTRAINT uq_exec_proposal_action UNIQUE (proposal_id, action_type),
    CONSTRAINT ck_exec_action_type CHECK (action_type IN ('APPLY_LABELS', 'POST_COMMENT')),
    CONSTRAINT ck_exec_key_nonblank CHECK (execution_key ~ '[^[:space:]]'),
    CONSTRAINT ck_exec_payload_not_json_null CHECK (payload_json <> 'null'::jsonb),
    CONSTRAINT ck_exec_status CHECK (
        status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT', 'SUCCEEDED', 'DEAD_LETTER')
    ),
    CONSTRAINT ck_exec_attempt_budget CHECK (
        attempt_count >= 0 AND max_attempts > 0 AND attempt_count <= max_attempts
    ),
    CONSTRAINT ck_exec_lease_version CHECK (lease_version >= 0),
    CONSTRAINT ck_exec_lease_ownership CHECK (
        (status = 'PROCESSING' AND lease_version > 0 AND locked_by IS NOT NULL
            AND locked_by ~ '[^[:space:]]' AND locked_until IS NOT NULL AND last_heartbeat_at IS NOT NULL)
        OR
        (status <> 'PROCESSING' AND locked_by IS NULL AND locked_until IS NULL AND last_heartbeat_at IS NULL)
    ),
    CONSTRAINT ck_exec_update_order CHECK (updated_at >= created_at)
);

COMMENT ON COLUMN action_executions.execution_key IS 'Application-supplied <proposalId>:<actionType> identity';
COMMENT ON COLUMN action_executions.payload_json IS 'Frozen approved action data to be verified by the executor';
COMMENT ON COLUMN action_executions.attempt_count IS 'Charged claims including expiry, subject to fenced throttle refunds';
COMMENT ON COLUMN action_executions.lease_version IS 'Lifetime claim counter and fencing token independent of refunds';

CREATE INDEX idx_exec_due ON action_executions (next_run_at, created_at)
    WHERE status IN ('PENDING', 'RETRY_WAIT');

CREATE INDEX idx_exec_leases ON action_executions (locked_until) WHERE status = 'PROCESSING';
