CREATE TABLE webhook_deliveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    delivery_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    action VARCHAR(64),
    repo_full_name VARCHAR(255) NOT NULL,
    issue_number INT,
    payload_hash TEXT NOT NULL,
    payload_json JSONB NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_webhook_deliveries_delivery_id UNIQUE (delivery_id),
    CONSTRAINT ck_deliveries_delivery_id_nonblank CHECK (delivery_id ~ '[^[:space:]]'),
    CONSTRAINT ck_deliveries_event_type_nonblank CHECK (event_type ~ '[^[:space:]]'),
    CONSTRAINT ck_deliveries_repo_nonblank CHECK (repo_full_name ~ '[^[:space:]]'),
    CONSTRAINT ck_deliveries_issue_positive CHECK (issue_number > 0),
    CONSTRAINT ck_deliveries_payload_hash CHECK (payload_hash COLLATE "C" ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_deliveries_payload_not_json_null CHECK (payload_json <> 'null'::jsonb)
);

COMMENT ON COLUMN webhook_deliveries.payload_hash IS 'Lowercase SHA-256 of the original request bytes';
COMMENT ON COLUMN webhook_deliveries.payload_json IS 'Parsed JSON payload; does not preserve the original request bytes';

CREATE INDEX idx_deliveries_hash ON webhook_deliveries (payload_hash, received_at);
