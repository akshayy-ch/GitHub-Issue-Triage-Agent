-- PostgreSQL needs this exact unique target to enforce the proposal's run/job pairing.
ALTER TABLE triage_runs ADD CONSTRAINT uq_runs_id_job UNIQUE (id, job_id);

CREATE TABLE proposed_actions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id UUID NOT NULL,
    job_id UUID NOT NULL,
    revision INT NOT NULL DEFAULT 1,
    proposed_labels TEXT[] NOT NULL DEFAULT '{}',
    duplicate_issue_number INT,
    triage_summary TEXT,
    rationale TEXT,
    evidence_json JSONB,
    draft_comment TEXT,
    confidence VARCHAR(10),
    needs_human_triage BOOLEAN NOT NULL DEFAULT false,
    validation_notes JSONB,
    approval_status VARCHAR(20) NOT NULL DEFAULT 'PENDING_APPROVAL',
    issue_snapshot_hash TEXT,
    reviewed_by VARCHAR(100),
    reviewed_by_github_id BIGINT,
    reviewed_at TIMESTAMPTZ,
    final_labels TEXT[],
    final_comment TEXT,
    approved_manifest_hash TEXT,
    rejection_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_proposals_run UNIQUE (run_id),
    CONSTRAINT fk_proposals_run_job FOREIGN KEY (run_id, job_id) REFERENCES triage_runs (id, job_id),
    CONSTRAINT fk_proposals_job FOREIGN KEY (job_id) REFERENCES triage_jobs (id),
    CONSTRAINT ck_proposals_revision CHECK (revision > 0),
    CONSTRAINT ck_proposals_duplicate CHECK (duplicate_issue_number > 0),
    CONSTRAINT ck_proposals_reviewer CHECK (reviewed_by_github_id > 0),
    CONSTRAINT ck_proposals_snapshot_hash CHECK (issue_snapshot_hash COLLATE "C" ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_proposals_manifest_hash CHECK (approved_manifest_hash COLLATE "C" ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_proposals_confidence CHECK (confidence IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_proposals_status CHECK (
        approval_status IN ('PENDING_APPROVAL', 'APPROVED', 'EXECUTED', 'EXECUTION_FAILED',
                            'REJECTED', 'SUPERSEDED', 'STALE')
    ),
    CONSTRAINT ck_proposals_update_order CHECK (updated_at >= created_at),
    CONSTRAINT ck_proposals_review_order CHECK (reviewed_at >= created_at)
);

COMMENT ON COLUMN proposed_actions.reviewed_by IS 'Display login at review time, separate from stable GitHub identity';
COMMENT ON COLUMN proposed_actions.issue_snapshot_hash IS 'Review snapshot digest including labels';
COMMENT ON COLUMN proposed_actions.approved_manifest_hash IS 'Digest of the canonical approved action manifest';

CREATE UNIQUE INDEX uq_live_proposal ON proposed_actions (job_id)
    WHERE approval_status IN ('PENDING_APPROVAL', 'APPROVED');

CREATE INDEX idx_proposals_status ON proposed_actions (approval_status, created_at);
CREATE INDEX idx_proposals_job ON proposed_actions (job_id);
