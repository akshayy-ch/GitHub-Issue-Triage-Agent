CREATE TABLE operational_state (
    instance uuid NOT NULL,
    role text NOT NULL CHECK(role IN ('api','worker','executor')),
    signal varchar(32) NOT NULL,
    state varchar(32) NOT NULL,
    reading bigint,
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(instance,signal)
);
CREATE INDEX operational_freshness ON operational_state(observed_at);
CREATE TABLE alert_state (
    condition_name varchar(32) PRIMARY KEY,
    opened boolean NOT NULL,
    available boolean NOT NULL,
    notified_at timestamptz NOT NULL
);
CREATE INDEX pending_review_age ON proposed_actions(created_at,id) WHERE approval_status='PENDING_APPROVAL';
CREATE INDEX delivery_retention ON webhook_deliveries(received_at,id) WHERE payload_json<>'{}'::jsonb;
CREATE INDEX run_retention ON triage_runs(completed_at,id) WHERE completed_at IS NOT NULL;
CREATE INDEX pending_job_age ON triage_jobs(created_at) WHERE status='PENDING';
CREATE INDEX pending_execution_age ON action_executions(created_at) WHERE status='PENDING';
CREATE INDEX execution_dead_letters ON action_executions(id) WHERE status='DEAD_LETTER';
