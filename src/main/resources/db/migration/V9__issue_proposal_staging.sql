-- The composite keys protect both directions of each identity relationship.
ALTER TABLE webhook_deliveries
    ADD COLUMN repository_key text COLLATE "C" GENERATED ALWAYS AS (lower(repo_full_name COLLATE "C")) STORED,
    ADD CONSTRAINT uq_delivery_identity UNIQUE (id, repository_key, issue_number);
ALTER TABLE triage_jobs ADD CONSTRAINT uq_job_delivery UNIQUE (id, delivery_id);
ALTER TABLE triage_runs ADD CONSTRAINT uq_run_issue UNIQUE (id, issue_number);

ALTER TABLE proposed_actions
    ADD COLUMN delivery_id uuid,
    ADD COLUMN repository_key text COLLATE "C",
    ADD COLUMN issue_number integer;

UPDATE proposed_actions p SET delivery_id=d.id, repository_key=d.repository_key, issue_number=d.issue_number
FROM triage_jobs j JOIN webhook_deliveries d ON d.id=j.delivery_id WHERE p.job_id=j.id;

ALTER TABLE proposed_actions
    ALTER COLUMN delivery_id SET NOT NULL,
    ALTER COLUMN repository_key SET NOT NULL,
    ALTER COLUMN issue_number SET NOT NULL,
    ADD CONSTRAINT fk_proposal_delivery FOREIGN KEY (job_id, delivery_id) REFERENCES triage_jobs(id, delivery_id),
    ADD CONSTRAINT fk_proposal_repo_issue FOREIGN KEY (delivery_id, repository_key, issue_number)
        REFERENCES webhook_deliveries(id, repository_key, issue_number),
    ADD CONSTRAINT fk_proposal_run_issue FOREIGN KEY (run_id, issue_number) REFERENCES triage_runs(id, issue_number);

-- Preserve the old insert shape. Supplied non-null identities must pass the same FKs.
CREATE FUNCTION derive_proposal_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT coalesce(NEW.delivery_id,d.id), coalesce(NEW.repository_key,d.repository_key),
           coalesce(NEW.issue_number,d.issue_number)
    INTO NEW.delivery_id, NEW.repository_key, NEW.issue_number
    FROM triage_jobs j JOIN webhook_deliveries d ON d.id=j.delivery_id WHERE j.id=NEW.job_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER proposal_identity BEFORE INSERT ON proposed_actions
    FOR EACH ROW EXECUTE FUNCTION derive_proposal_identity();

CREATE INDEX idx_proposal_history ON proposed_actions(repository_key,issue_number,job_id);
-- Any historical conflict aborts the entire migration. Never change historical decisions.
CREATE UNIQUE INDEX uq_pending_issue ON proposed_actions(repository_key,issue_number)
    WHERE approval_status='PENDING_APPROVAL';
