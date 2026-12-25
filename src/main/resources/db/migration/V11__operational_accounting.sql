-- Fixed-cardinality aggregates. Every increment commits or rolls back with its source transition.
CREATE TABLE operational_totals (
    metric varchar(64) NOT NULL,
    dimension varchar(64) NOT NULL DEFAULT '',
    samples bigint NOT NULL CHECK (samples >= 0),
    amount numeric NOT NULL CHECK (amount >= 0),
    peak numeric NOT NULL CHECK (peak >= 0),
    PRIMARY KEY(metric, dimension)
);

CREATE FUNCTION record_sample(m text, d text, v numeric) RETURNS void LANGUAGE sql AS $$
    INSERT INTO operational_totals VALUES (m,d,1,v,v)
    ON CONFLICT (metric,dimension) DO UPDATE SET
        samples=operational_totals.samples+1, amount=operational_totals.amount+excluded.amount,
        peak=greatest(operational_totals.peak,excluded.peak)
$$;

ALTER TABLE model_invocations ADD COLUMN reserved_at timestamptz, ADD COLUMN settled_at timestamptz,
    ADD COLUMN protocol_invalid boolean;
ALTER TABLE model_invocations ALTER COLUMN reserved_at SET DEFAULT clock_timestamp();
CREATE INDEX model_by_reservation ON model_invocations(reserved_at) WHERE reserved_at IS NOT NULL;
CREATE INDEX model_by_settlement ON model_invocations(settled_at) WHERE settled_at IS NOT NULL;
INSERT INTO operational_totals
    SELECT 'cost','',count(*),coalesce(sum(accounted_cost),0),coalesce(max(accounted_cost),0)
    FROM model_invocations;

CREATE FUNCTION observe_turn() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        PERFORM record_sample('cost','',NEW.accounted_cost);
    ELSIF OLD.disposition='RESERVED' AND NEW.disposition<>'RESERVED' THEN
        NEW.settled_at := clock_timestamp();
        PERFORM record_sample('cost','',NEW.accounted_cost-OLD.accounted_cost);
        IF NEW.disposition='OBSERVED' THEN
            IF NEW.usage_json->>'prompt' IS NOT NULL THEN
                PERFORM record_sample('tokens','in',(NEW.usage_json->>'prompt')::numeric);
            END IF;
            IF NEW.usage_json->>'candidates' IS NOT NULL THEN
                PERFORM record_sample('tokens','out',(NEW.usage_json->>'candidates')::numeric);
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER observe_turn AFTER INSERT ON model_invocations
    FOR EACH ROW EXECUTE FUNCTION observe_turn();
CREATE TRIGGER settle_turn BEFORE UPDATE OF disposition ON model_invocations
    FOR EACH ROW EXECUTE FUNCTION observe_turn();

ALTER TABLE triage_jobs ADD COLUMN terminal_at timestamptz, ADD COLUMN elapsed_seconds numeric;
CREATE INDEX terminal_jobs ON triage_jobs(terminal_at) WHERE terminal_at IS NOT NULL;
CREATE FUNCTION observe_job() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.terminal_at IS NULL AND OLD.status IN ('PROCESSING','PENDING','RETRY_WAIT')
        AND NEW.status IN ('DEAD_LETTER','SKIPPED','SUCCEEDED') THEN
        NEW.terminal_at := clock_timestamp();
        SELECT greatest(0,extract(epoch FROM NEW.terminal_at-received_at)) INTO NEW.elapsed_seconds
            FROM webhook_deliveries WHERE id=NEW.delivery_id;
        IF NEW.status='SKIPPED' AND NOT EXISTS
            (SELECT FROM triage_runs WHERE job_id=NEW.id AND lease_version=NEW.lease_version) THEN
            PERFORM record_sample('runs','skipped:none',1);
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER observe_job BEFORE UPDATE OF status ON triage_jobs
    FOR EACH ROW EXECUTE FUNCTION observe_job();

CREATE FUNCTION observe_run() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM record_sample('runs',lower(NEW.status)||':'||lower(coalesce(NEW.termination_reason,'none')),1);
    PERFORM record_sample('tools','',(SELECT count(*) FROM tool_invocations WHERE run_id=NEW.id));
    RETURN NEW;
END $$;
CREATE TRIGGER observe_run AFTER UPDATE OF status ON triage_runs
    FOR EACH ROW WHEN (OLD.status='RUNNING' AND NEW.status<>'RUNNING') EXECUTE FUNCTION observe_run();

ALTER TABLE proposed_actions ADD COLUMN staged_comment_digest bytea, ADD COLUMN expired_at timestamptz;
CREATE FUNCTION draft_digest(body text) RETURNS bytea LANGUAGE sql IMMUTABLE AS $$
    SELECT sha256(convert_to(coalesce(replace(body,E'\r\n',E'\n'),''),'UTF8'))
$$;
CREATE FUNCTION observe_review() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        NEW.staged_comment_digest := draft_digest(NEW.draft_comment);
    ELSIF OLD.approval_status='PENDING_APPROVAL' AND NEW.approval_status IN ('APPROVED','REJECTED','STALE') THEN
        PERFORM record_sample('reviews',lower(NEW.approval_status),1);
        IF NEW.approval_status='APPROVED' AND OLD.staged_comment_digest<>draft_digest(NEW.final_comment) THEN
            PERFORM record_sample('edited','',1);
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER observe_review BEFORE INSERT OR UPDATE OF approval_status ON proposed_actions
    FOR EACH ROW EXECUTE FUNCTION observe_review();

CREATE FUNCTION observe_execution() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM record_sample('actions',lower(NEW.action_type)||':'||
        CASE WHEN NEW.error_class='STALE' THEN 'stale'
             WHEN NEW.status='RETRY_WAIT' THEN 'retried' ELSE lower(NEW.status) END,1);
    RETURN NEW;
END $$;
CREATE TRIGGER observe_execution AFTER UPDATE OF status ON action_executions
    FOR EACH ROW WHEN (OLD.status<>NEW.status AND NEW.status IN ('RETRY_WAIT','SUCCEEDED','DEAD_LETTER'))
    EXECUTE FUNCTION observe_execution();
