package com.akshay.triageagent.queue;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import com.akshay.triageagent.agent.*;

/** Called only inside finalizeAgent, with the current job already locked. */
final class ProposalStager {
    private ProposalStager() {}

    static void lockIssue(JdbcTemplate jdbc,JobContext job) {
        jdbc.queryForObject("""
                SELECT pg_advisory_xact_lock(hashtextextended(
                    'triage-proposal:v1:' || d.repository_key || ':' || d.issue_number::text,0))
                FROM triage_jobs j JOIN webhook_deliveries d ON d.id=j.delivery_id
                WHERE j.id=? AND d.issue_number=? AND d.repository_key=? AND d.id=?
                """, (rs,i)->true,job.jobId(),job.issueNumber(),job.repository(),job.deliveryId());
    }

    private record Prior(UUID id,UUID run,boolean newer,String status) {}

    static void stage(JdbcTemplate jdbc,JobQueue jobs,RunContext run,String hash,ValidatedResult answer) {
        var job=run.job;
        var history=jdbc.query("""
                SELECT p.id,p.run_id,
                    (j.issue_updated_at,d.received_at,j.id) > (incoming.issue_updated_at,event.received_at,incoming.id),
                    p.approval_status
                FROM triage_jobs incoming JOIN webhook_deliveries event ON event.id=incoming.delivery_id
                JOIN proposed_actions p ON p.repository_key=event.repository_key AND p.issue_number=event.issue_number
                JOIN triage_jobs j ON j.id=p.job_id JOIN webhook_deliveries d ON d.id=j.delivery_id
                JOIN triage_runs r ON r.id=p.run_id
                WHERE incoming.id=?
                ORDER BY p.id FOR UPDATE OF p,r
                """,(rs,i)->new Prior(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
                        rs.getBoolean(3),rs.getString(4)),job.jobId());
        jobs.verify(job);
        boolean stale=history.stream().anyMatch(Prior::newer);
        if (!stale) {
            for (Prior prior : history) {
                if (!"PENDING_APPROVAL".equals(prior.status())) continue;
                jdbc.update("""
                        UPDATE proposed_actions SET approval_status='SUPERSEDED',revision=revision+1,
                            updated_at=clock_timestamp() WHERE id=? AND approval_status='PENDING_APPROVAL'
                        """,prior.id());
                jdbc.update("""
                        UPDATE triage_runs SET status='SUPERSEDED'
                        WHERE id=? AND status IN ('AWAITING_APPROVAL','NEEDS_HUMAN')
                        """,prior.run());
            }
        }
        jobs.verify(job);
        var result=answer;
        if (!answer.fallback()) {
            try { run.check(); }
            catch (RunLimit deadline) { result=ValidatedResult.human(deadline.reason()); }
        }
        var notes=new java.util.ArrayList<>(run.notesFor(result));
        if (stale) notes.addFirst(new ValidatedResult.Note("order","OLDER_EVENT"));
        if (history.stream().anyMatch(p -> "APPROVED".equals(p.status())))
            notes.addFirst(new ValidatedResult.Note("order","APPROVED_WORK_EXISTS"));
        if (jdbc.queryForObject("SELECT commit_sha IS NULL FROM triage_runs WHERE id=?",Boolean.class,run.runId))
            notes.addFirst(new ValidatedResult.Note("snapshot","UNAVAILABLE"));
        var proposal = jdbc.queryForObject("""
                INSERT INTO proposed_actions(run_id,job_id,proposed_labels,duplicate_issue_number,triage_summary,
                    rationale,evidence_json,draft_comment,confidence,needs_human_triage,issue_snapshot_hash,
                    validation_notes,approval_status)
                VALUES (?,?,ARRAY(SELECT jsonb_array_elements_text(?::jsonb)),?,?,?,?::jsonb,?,?,?,?,?::jsonb,?)
                RETURNING id
                """,java.util.UUID.class,run.runId,job.jobId(),Json.encode(result.labels()),result.duplicateOfIssue(),result.summary(),
                result.rationale(),Json.encode(result.evidence()),result.draftComment(),result.confidence().name(),
                result.needsHumanTriage(),hash,Json.encode(notes.stream().limit(64).toList()),stale?"SUPERSEDED":"PENDING_APPROVAL");
        com.akshay.triageagent.observability.Correlation.committed("staged",
                com.akshay.triageagent.observability.Correlation.proposal(jdbc,proposal,null));
        if (jdbc.update("""
                UPDATE triage_runs SET status=?, termination_reason=?,latency_ms=?,completed_at=clock_timestamp()
                WHERE id=? AND status='RUNNING'
                """,stale?"SUPERSEDED":result.needsHumanTriage()?"NEEDS_HUMAN":"AWAITING_APPROVAL",
                result.fallback()?"REPAIR_FALLBACK":"COMPLETED",run.elapsed(),run.runId)!=1) throw new LostLeaseException();
    }
}
