CREATE TABLE tool_invocations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id UUID NOT NULL,
    step_index INT NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    arguments_json JSONB,
    result_json JSONB,
    duration_ms BIGINT,
    success BOOLEAN NOT NULL,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_invocations_run FOREIGN KEY (run_id) REFERENCES triage_runs (id) ON DELETE CASCADE,
    CONSTRAINT uq_invocations_run_step UNIQUE (run_id, step_index),
    CONSTRAINT ck_invocations_step_nonnegative CHECK (step_index >= 0),
    CONSTRAINT ck_invocations_tool_name_nonblank CHECK (tool_name ~ '[^[:space:]]'),
    CONSTRAINT ck_invocations_duration_nonnegative CHECK (duration_ms >= 0)
);

COMMENT ON COLUMN tool_invocations.arguments_json IS 'Structured arguments; redact sensitive values and bound size before persistence';
COMMENT ON COLUMN tool_invocations.result_json IS 'Untrusted structured results; redact sensitive values and truncate before persistence';
COMMENT ON COLUMN tool_invocations.error_message IS 'Sanitized diagnostic information only';
