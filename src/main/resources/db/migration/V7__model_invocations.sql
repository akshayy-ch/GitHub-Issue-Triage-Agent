-- Existing fake and historical runs have no M5 snapshot or invocation ledger.
ALTER TABLE triage_runs ADD COLUMN snapshot_json JSONB,
    ADD COLUMN replay_hash TEXT CHECK (replay_hash COLLATE "C" ~ '^[0-9a-f]{64}$');

CREATE TABLE model_invocations (
    run_id UUID NOT NULL,
    turn INT NOT NULL CHECK (turn BETWEEN 1 AND 6),
    pricing_version VARCHAR(64) NOT NULL,
    usd_per_million NUMERIC(12,6) NOT NULL CHECK (usd_per_million > 0),
    reserved_input INT NOT NULL CHECK (reserved_input BETWEEN 1 AND 30000),
    reserved_output INT NOT NULL CHECK (reserved_output BETWEEN 1 AND 4096),
    reserved_cost NUMERIC(10,6) NOT NULL CHECK (reserved_cost > 0),
    accounted_cost NUMERIC(10,6) NOT NULL CHECK (accounted_cost >= reserved_cost),
    disposition TEXT NOT NULL CHECK (disposition IN ('RESERVED','OBSERVED','MISSING','UNCERTAIN','NOT_SENT')),
    usage_json JSONB,
    provider_version VARCHAR(150),
    http_status INT CHECK (http_status BETWEEN 100 AND 599),
    latency_ms BIGINT CHECK (latency_ms >= 0),
    PRIMARY KEY (run_id, turn),
    CONSTRAINT fk_model_run FOREIGN KEY (run_id) REFERENCES triage_runs(id) ON DELETE CASCADE,
    CHECK (disposition <> 'OBSERVED' OR usage_json IS NOT NULL)
);
