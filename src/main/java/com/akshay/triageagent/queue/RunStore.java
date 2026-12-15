package com.akshay.triageagent.queue;

import java.util.UUID;

import com.akshay.triageagent.agent.*;
import com.akshay.triageagent.github.GithubResponses.Issue;
import org.springframework.jdbc.core.JdbcTemplate;

final class RunStore implements RunJournal {
    private final JdbcTemplate jdbc;
    private final JobQueue jobs;
    private final JobContext job;
    private final UUID id;
    private final Pricing pricing;

    RunStore(JdbcTemplate jdbc, JobQueue jobs, JobContext job, Pricing pricing) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.job = job;
        this.pricing = pricing;
        this.id = UUID.randomUUID();
    }

    UUID start(Issue issue, Prompts prompts, String version) {
        if (JobQueue.BOOT_VERSION == null || JobQueue.AI_VERSION == null) throw new FatalException();
        return jobs.guarded(job, () -> {
            jdbc.update("""
                INSERT INTO triage_runs(id,job_id,lease_version,issue_number,issue_title,issue_body,model_name,
                    prompt_version,spring_boot_version,spring_ai_version,started_at,snapshot_json,replay_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,clock_timestamp(),?::jsonb,?)
                """, id, job.jobId(), job.leaseVersion(), issue.number(), issue.title(), issue.body(), pricing.model(),
                    version, JobQueue.BOOT_VERSION, JobQueue.AI_VERSION, Json.encode(issue), prompts.replayHash());
            return id;
        });
    }

    private void lockRun() {
        if (jdbc.queryForList("""
                SELECT id FROM triage_runs WHERE id=? AND job_id=? AND lease_version=? AND status='RUNNING' FOR UPDATE
                """, UUID.class, id, job.jobId(), job.leaseVersion()).size() != 1) throw new LostLeaseException();
    }

    @Override public void reserve(Reservation r) {
        jobs.guarded(job, () -> {
            lockRun();
            jdbc.update("""
                INSERT INTO model_invocations(run_id,turn,pricing_version,usd_per_million,reserved_input,
                    reserved_output,reserved_cost,accounted_cost,disposition) VALUES (?,?,?,?,?,?,?,?,'RESERVED')
                """, id, r.turn(), pricing.version(), pricing.usdPerMillion(), r.input(), r.output(), r.cost(), r.cost());
            return jdbc.update("UPDATE triage_runs SET estimated_cost_usd=estimated_cost_usd+? WHERE id=?", r.cost(), id);
        });
    }

    @Override public void reconcile(Reservation r, Observation o) {
        jobs.guarded(job, () -> {
            lockRun();
            if (jdbc.update("""
                UPDATE model_invocations SET disposition=?,usage_json=?::jsonb,provider_version=?,http_status=?,
                    latency_ms=?,accounted_cost=? WHERE run_id=? AND turn=? AND disposition='RESERVED'
                """, o.disposition(), o.usage() == null ? null : Json.encode(o.usage()), o.version(), o.status(),
                    o.millis(), o.cost(), id, r.turn()) != 1) throw new LostLeaseException();
            Usage usage = "OBSERVED".equals(o.disposition()) ? o.usage() : null;
            return jdbc.update("""
                UPDATE triage_runs SET tokens_in=tokens_in+?, tokens_out=tokens_out+?,
                    estimated_cost_usd=estimated_cost_usd+? WHERE id=?
                """, usage == null || usage.prompt() == null ? 0 : usage.prompt(),
                    usage == null || usage.candidates() == null ? 0 : usage.candidates(),
                    o.cost().subtract(r.cost()), id);
        });
    }

    @Override public void tool(Tool t) {
        jobs.guarded(job, () -> {
            lockRun();
            return jdbc.update("""
                INSERT INTO tool_invocations(run_id,step_index,tool_name,arguments_json,result_json,duration_ms,
                    success,error_message) VALUES (?,?,'findSimilarIssues',?::jsonb,?::jsonb,?,?,?)
                """, id, t.step(), t.arguments(), t.result(), t.millis(), t.success(), t.error());
        });
    }

    void stage(RunContext run, String hash, TriageResult result) {
        jobs.finalizeAgent(job, null, () -> {
            lockRun();
            run.check();
            jdbc.update("""
                INSERT INTO proposed_actions(run_id,job_id,proposed_labels,duplicate_issue_number,triage_summary,
                    rationale,evidence_json,draft_comment,confidence,needs_human_triage,issue_snapshot_hash)
                VALUES (?,?,ARRAY(SELECT jsonb_array_elements_text(?::jsonb)),?,?,?,?::jsonb,?,?,?,?)
                """, id, job.jobId(), Json.encode(result.labels()), result.duplicateOfIssue(), result.summary(),
                    result.rationale(), Json.encode(result.evidence()), result.draftComment(), result.confidence().name(),
                    result.needsHumanTriage(), hash);
            if (jdbc.update("""
                UPDATE triage_runs SET status='AWAITING_APPROVAL', termination_reason='COMPLETED',
                    latency_ms=?,completed_at=clock_timestamp() WHERE id=? AND status='RUNNING'
                """, run.elapsed(), id) != 1) throw new LostLeaseException();
            run.completed();
        });
    }
}
