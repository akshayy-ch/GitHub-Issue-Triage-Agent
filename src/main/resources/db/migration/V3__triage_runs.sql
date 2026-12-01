CREATE TABLE triage_runs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    job_id UUID NOT NULL,
    lease_version BIGINT NOT NULL,
    issue_number INT NOT NULL,
    issue_title TEXT NOT NULL,
    issue_body TEXT,
    model_name VARCHAR(100),
    prompt_version VARCHAR(20),
    commit_sha VARCHAR(64),
    status VARCHAR(20) NOT NULL DEFAULT 'RUNNING',
    termination_reason VARCHAR(30),
    tokens_in INT NOT NULL DEFAULT 0,
    tokens_out INT NOT NULL DEFAULT 0,
    estimated_cost_usd NUMERIC(10,6) NOT NULL DEFAULT 0,
    latency_ms BIGINT,
    error TEXT,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    spring_boot_version VARCHAR(64),
    spring_ai_version VARCHAR(64),
    CONSTRAINT fk_runs_job FOREIGN KEY (job_id) REFERENCES triage_jobs (id),
    CONSTRAINT uq_runs_job_lease UNIQUE (job_id, lease_version),
    CONSTRAINT ck_runs_lease_positive CHECK (lease_version > 0),
    CONSTRAINT ck_runs_issue_positive CHECK (issue_number > 0),
    CONSTRAINT ck_runs_status CHECK (
        status IN ('RUNNING', 'AWAITING_APPROVAL', 'NEEDS_HUMAN', 'COMPLETED', 'FAILED', 'SUPERSEDED')
    ),
    CONSTRAINT ck_runs_termination_reason CHECK (
        termination_reason IN ('COMPLETED', 'TOOL_CAP', 'TURN_CAP', 'DEADLINE', 'BUDGET',
                               'LEASE_LOST', 'MODEL_ERROR', 'REPAIR_FALLBACK')
    ),
    CONSTRAINT ck_runs_tokens_in_nonnegative CHECK (tokens_in >= 0),
    CONSTRAINT ck_runs_tokens_out_nonnegative CHECK (tokens_out >= 0),
    CONSTRAINT ck_runs_cost_nonnegative_finite CHECK (
        estimated_cost_usd >= 0 AND estimated_cost_usd < 'Infinity'::numeric
    ),
    CONSTRAINT ck_runs_latency_nonnegative CHECK (latency_ms >= 0),
    CONSTRAINT ck_runs_completion_order CHECK (completed_at >= started_at),
    CONSTRAINT ck_runs_spring_boot_version_nonblank CHECK (spring_boot_version ~ '[^[:space:]]'),
    CONSTRAINT ck_runs_spring_ai_version_nonblank CHECK (spring_ai_version ~ '[^[:space:]]')
);

COMMENT ON COLUMN triage_runs.lease_version IS 'Historical fencing token for this run; live ownership must be validated by the application';
COMMENT ON COLUMN triage_runs.issue_title IS 'Untrusted source issue title';
COMMENT ON COLUMN triage_runs.issue_body IS 'Untrusted source issue body';
COMMENT ON COLUMN triage_runs.error IS 'Sanitized diagnostic information only';
COMMENT ON COLUMN triage_runs.spring_boot_version IS 'Actual Spring Boot version of the build that created the run';
COMMENT ON COLUMN triage_runs.spring_ai_version IS 'Actual Spring AI version of the build that created the run';

CREATE INDEX idx_runs_issue ON triage_runs (issue_number);
