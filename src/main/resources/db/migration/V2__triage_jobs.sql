CREATE TABLE triage_jobs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    delivery_id UUID NOT NULL,
    idempotency_key TEXT NOT NULL,
    issue_updated_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 4,
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_version BIGINT NOT NULL DEFAULT 0,
    locked_by VARCHAR(100),
    locked_until TIMESTAMPTZ,
    last_heartbeat_at TIMESTAMPTZ,
    last_error TEXT,
    error_class VARCHAR(20),
    skip_reason VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_jobs_delivery FOREIGN KEY (delivery_id) REFERENCES webhook_deliveries (id),
    CONSTRAINT ck_jobs_idempotency_key CHECK (idempotency_key COLLATE "C" ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_jobs_status CHECK (
        status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT', 'SUCCEEDED', 'SKIPPED', 'DEAD_LETTER')
    ),
    CONSTRAINT ck_jobs_attempt_budget CHECK (
        attempt_count >= 0 AND max_attempts > 0 AND attempt_count <= max_attempts
    ),
    CONSTRAINT ck_jobs_lease_version CHECK (lease_version >= 0),
    CONSTRAINT ck_jobs_lease_ownership CHECK (
        (status = 'PROCESSING' AND lease_version > 0 AND locked_by IS NOT NULL
            AND locked_by ~ '[^[:space:]]' AND locked_until IS NOT NULL AND last_heartbeat_at IS NOT NULL)
        OR
        (status <> 'PROCESSING' AND locked_by IS NULL AND locked_until IS NULL AND last_heartbeat_at IS NULL)
    )
);

COMMENT ON COLUMN triage_jobs.attempt_count IS 'Charged attempts, including expired claims unless explicitly refunded for classified throttling';
COMMENT ON COLUMN triage_jobs.lease_version IS 'Lifetime claim counter and fencing token; never decremented by queue operations';
COMMENT ON COLUMN triage_jobs.issue_updated_at IS 'Source issue revision timestamp, not a unique ordering key';

CREATE UNIQUE INDEX uq_active_job ON triage_jobs (idempotency_key)
    WHERE status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT');

CREATE INDEX idx_jobs_due ON triage_jobs (next_run_at, created_at)
    WHERE status IN ('PENDING', 'RETRY_WAIT');

CREATE INDEX idx_jobs_leases ON triage_jobs (locked_until) WHERE status = 'PROCESSING';

CREATE INDEX idx_jobs_delivery ON triage_jobs (delivery_id);
