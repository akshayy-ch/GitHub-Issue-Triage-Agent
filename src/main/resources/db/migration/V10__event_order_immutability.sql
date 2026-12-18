-- No rewrite or change to normal queue, review or execution state.
-- AFTER checks see the final values, including defaults and any BEFORE triggers.
CREATE FUNCTION reject_event_reassignment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Immutable event identity or ordering input changed on %', TG_TABLE_NAME
        USING ERRCODE = '23514', CONSTRAINT = TG_NAME;
END;
$$;

CREATE TRIGGER immutable_delivery_event AFTER UPDATE ON webhook_deliveries
    FOR EACH ROW WHEN (
        (OLD.id, OLD.delivery_id, OLD.repo_full_name, OLD.issue_number, OLD.received_at)
        IS DISTINCT FROM (NEW.id, NEW.delivery_id, NEW.repo_full_name, NEW.issue_number, NEW.received_at))
    EXECUTE FUNCTION reject_event_reassignment();

CREATE TRIGGER immutable_job_event AFTER UPDATE ON triage_jobs
    FOR EACH ROW WHEN ((OLD.id, OLD.delivery_id, OLD.issue_updated_at)
        IS DISTINCT FROM (NEW.id, NEW.delivery_id, NEW.issue_updated_at))
    EXECUTE FUNCTION reject_event_reassignment();

-- A valid replacement tuple could satisfy all V9 foreign keys while moving history.
CREATE TRIGGER immutable_run_event AFTER UPDATE ON triage_runs
    FOR EACH ROW WHEN ((OLD.id, OLD.job_id, OLD.issue_number)
        IS DISTINCT FROM (NEW.id, NEW.job_id, NEW.issue_number))
    EXECUTE FUNCTION reject_event_reassignment();

CREATE TRIGGER immutable_proposal_event AFTER UPDATE ON proposed_actions
    FOR EACH ROW WHEN ((OLD.run_id, OLD.job_id, OLD.delivery_id, OLD.repository_key, OLD.issue_number)
        IS DISTINCT FROM (NEW.run_id, NEW.job_id, NEW.delivery_id, NEW.repository_key, NEW.issue_number))
    EXECUTE FUNCTION reject_event_reassignment();
