-- Retain V7 rows and constraints. Reconcile even extreme SDK integer counters
-- without overflowing the per-turn charge or the six-turn aggregate.
ALTER TABLE model_invocations
    ALTER COLUMN accounted_cost TYPE NUMERIC(18,6),
    ADD CONSTRAINT ck_invocation_finite CHECK (
        usd_per_million < 'Infinity'::numeric AND reserved_cost < 'Infinity'::numeric
        AND accounted_cost < 'Infinity'::numeric),
    ADD CONSTRAINT ck_invocation_usage_object CHECK (jsonb_typeof(usage_json) = 'object');

ALTER TABLE triage_runs
    ALTER COLUMN tokens_in TYPE BIGINT,
    ALTER COLUMN tokens_out TYPE BIGINT,
    ALTER COLUMN estimated_cost_usd TYPE NUMERIC(18,6),
    ADD CONSTRAINT ck_run_snapshot_object CHECK (jsonb_typeof(snapshot_json) = 'object');
