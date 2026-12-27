package com.akshay.triageagent.approval;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.github.GithubResponses.Issue;
import com.akshay.triageagent.approval.Confirmations.Binding;
import com.akshay.triageagent.approval.Confirmations.Selection;
import com.akshay.triageagent.approval.Reviewers.Reviewer;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
@Profile("api")
class ReviewStore {
    record Proposal(UUID id, UUID run, String repo, int number, String issueId, int revision,
                    String status, String snapshot, String sha, String evidence, List<String> labels,
                    String comment, Map<String, Object> details) {
        void pending(int expected) {
            if (revision != expected || !"PENDING_APPROVAL".equals(status)) throw conflict();
        }
    }

    private final JdbcTemplate db;
    private final Confirmations confirmations;

    ReviewStore(JdbcTemplate db, Confirmations confirmations) {
        this.db = db;
        this.confirmations = confirmations;
    }

    void recordConflict() {
        try { db.queryForList("SELECT record_sample('reviews','conflict',1)"); }
        catch (org.springframework.dao.DataAccessException unavailable) {
            org.slf4j.LoggerFactory.getLogger(ReviewStore.class).warn("snapshot_failed");
        }
    }

    static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }

    Map<String, Object> counts(String repo) {
        return db.queryForMap("""
                SELECT count(*) FILTER (WHERE approval_status='PENDING_APPROVAL') AS pending,
                       count(*) FILTER (WHERE approval_status='PENDING_APPROVAL' AND needs_human_triage) AS human,
                       count(*) FILTER (WHERE approval_status='STALE') AS stale,
                       count(*) FILTER (WHERE approval_status='EXECUTED') AS executed,
                       count(*) FILTER (WHERE approval_status='EXECUTION_FAILED') AS failed,
                       count(*) AS total
                FROM proposed_actions WHERE repository_key=?
                """, repo);
    }

    List<Map<String, Object>> page(String repo, int page) {
        return proposals(repo, page, "PENDING_APPROVAL", "", 20);
    }

    List<Map<String, Object>> proposals(String repo, int page, String status, String query, int limit) {
        return db.queryForList("""
                SELECT p.id, p.issue_number, r.issue_title, p.needs_human_triage, p.approval_status,
                       to_char(p.created_at AT TIME ZONE 'UTC','Mon DD, YYYY · HH24:MI') AS created_at
                FROM proposed_actions p JOIN triage_runs r ON p.run_id=r.id
                WHERE p.repository_key=? AND (?='ALL' OR p.approval_status=?)
                  AND (?='' OR strpos(lower(r.issue_title),lower(?))>0 OR p.issue_number::text=?)
                ORDER BY p.created_at DESC,p.id DESC LIMIT ? OFFSET ?
                """, repo, status, status, query, query, query.replaceFirst("^#", ""), limit, page * 20);
    }

    List<Map<String, Object>> activity(String repo, int page, int limit) {
        // Only retained events and the latest state per action, never inferred intermediate transitions.
        return db.queryForList("""
                SELECT p.id, p.issue_number, r.issue_title, e.kind, e.state,
                       to_char(e.at_time AT TIME ZONE 'UTC','Mon DD, YYYY · HH24:MI') AS happened
                FROM proposed_actions p JOIN triage_runs r ON p.run_id=r.id
                CROSS JOIN LATERAL (
                    SELECT p.created_at, 'Proposal', 'Created'
                    UNION ALL
                    SELECT p.reviewed_at, 'Review',
                           CASE WHEN p.approval_status='REJECTED' THEN 'Rejected' ELSE 'Approved' END
                    WHERE p.reviewed_at IS NOT NULL AND
                          (p.approval_status='REJECTED' OR p.approved_manifest_hash IS NOT NULL)
                    UNION ALL
                    SELECT a.updated_at, a.action_type, a.status FROM action_executions a WHERE a.proposal_id=p.id
                ) e(at_time,kind,state)
                WHERE p.repository_key=?
                ORDER BY e.at_time DESC,p.id DESC,e.kind LIMIT ? OFFSET ?
                """, repo, limit, page * 20);
    }

    List<Map<String, Object>> tools(UUID run) {
        // Never select raw arguments, results or exception messages.
        return db.queryForList("""
                SELECT step_index, tool_name, duration_ms, success, pg_column_size(result_json) AS result_bytes
                FROM tool_invocations WHERE run_id=? ORDER BY step_index LIMIT 10
                """, run);
    }

    List<Map<String, Object>> executions(UUID proposal) {
        return db.queryForList("""
                SELECT id,action_type,status,lease_version,attempt_count,updated_at,next_run_at,external_ref,error_class,last_error
                FROM action_executions
                WHERE proposal_id=? ORDER BY action_type
                """, proposal);
    }

    Proposal read(String repo, UUID id, boolean lock) {
        var rows = db.query("""
                SELECT p.run_id,p.issue_number,p.revision,p.approval_status,p.issue_snapshot_hash,
                       r.snapshot_json->>'id' AS issue_id,r.commit_sha,p.evidence_json::text,
                       CASE WHEN p.final_labels IS NULL THEN p.proposed_labels ELSE p.final_labels END AS labels,
                       CASE WHEN p.final_labels IS NULL THEN p.draft_comment ELSE p.final_comment END AS comment,
                       r.issue_title,r.issue_body,p.triage_summary,p.rationale,p.duplicate_issue_number,
                       p.confidence,p.needs_human_triage,p.validation_notes::text,
                       r.model_name,r.latency_ms,r.estimated_cost_usd
                FROM proposed_actions p JOIN triage_runs r ON p.run_id=r.id
                WHERE p.repository_key=? AND p.id=?
                """ + (lock ? " FOR UPDATE OF p" : ""), (rs, index) -> {
            var fields = new java.util.LinkedHashMap<String, Object>();
            for (int i = 11; i <= rs.getMetaData().getColumnCount(); i++) {
                fields.put(rs.getMetaData().getColumnLabel(i), rs.getString(i));
            }
            return new Proposal(id, rs.getObject(1, UUID.class), repo, rs.getInt(2), rs.getString(6),
                    rs.getInt(3), rs.getString(4), rs.getString(5), rs.getString(7), rs.getString(8),
                    List.of((String[]) rs.getArray(9).getArray()), rs.getString(10), fields);
        }, repo, id);
        if (rows.size() != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return rows.getFirst();
    }

    private Proposal locked(Proposal before) {
        // Same namespace, encoding and order as ProposalStager. Never acquire job locks here.
        db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                "triage-proposal:v1:" + before.repo + ":" + before.number);
        var p = read(before.repo, before.id, true);
        p.pending(before.revision);
        if (!p.equals(before)) throw conflict();
        return p;
    }

    private static final String TARGET = """
             WHERE id=? AND run_id=? AND repository_key=? AND issue_number=?
               AND revision=? AND approval_status='PENDING_APPROVAL'
            """;

    private void change(Proposal p, String sql, Object... values) {
        var args = new java.util.ArrayList<>(java.util.Arrays.asList(values));
        args.addAll(List.of(p.id, p.run, p.repo, p.number, p.revision));
        if (db.update("UPDATE proposed_actions SET revision=revision+1,updated_at=clock_timestamp(), "
                + sql + TARGET, args.toArray()) != 1) throw conflict();
        com.akshay.triageagent.observability.Correlation.committed(sql.contains("APPROVED") ? "approved" :
                sql.contains("REJECTED") ? "rejected" : "saved",
                com.akshay.triageagent.observability.Correlation.proposal(db,p.id,null));
    }

    @Transactional(timeout = 5, isolation = Isolation.READ_COMMITTED)
    public void save(Proposal before, Selection actions) {
        change(locked(before), """
                proposed_labels=ARRAY(SELECT jsonb_array_elements_text(?::jsonb)),draft_comment=?
                """, Json.encode(actions.labels()), actions.comment());
    }

    @Transactional(timeout = 5, isolation = Isolation.READ_COMMITTED)
    public void reject(Proposal before, Reviewer actor, String reason) {
        change(locked(before), """
                approval_status='REJECTED',reviewed_by_github_id=?,reviewed_by=?,
                reviewed_at=clock_timestamp(),rejection_reason=?
                """, actor.id(), actor.login(), reason);
    }

    @Transactional(timeout = 5, isolation = Isolation.READ_COMMITTED)
    public void approve(Proposal before, Reviewer actor, Issue issue,
                        Selection actions, UUID ticket) {
        var p = locked(before);
        var binding = binding(p, actor, issue, actions);
        if (!Long.toString(issue.id()).equals(p.issueId) || issue.number() != p.number || !"open".equals(issue.state())
                || (ticket == null ? !binding.snapshot().equals(p.snapshot) : !confirmations.consume(ticket, binding))) {
            throw conflict();
        }
        var manifest = new ApprovedManifest(p.id, p.run, p.revision + 1, p.repo, p.number,
                SnapshotHash.content(issue), actions.labels(), actions.comment());
        change(p, """
                approval_status='APPROVED',reviewed_by_github_id=?,reviewed_by=?,reviewed_at=clock_timestamp(),
                final_labels=ARRAY(SELECT jsonb_array_elements_text(?::jsonb)),final_comment=?,approved_manifest_hash=?
                """, actor.id(), actor.login(), Json.encode(manifest.labels()), manifest.comment(), manifest.hash());
        for (var execution : manifest.executions()) {
            if (db.update("""
                    INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json)
                    VALUES (?,?,?,?::jsonb)
                    """, p.id, execution.type(), execution.key(), execution.payload()) != 1) throw conflict();
        }
    }

    static Binding binding(Proposal p, Reviewer actor, Issue issue,
                           Selection actions) {
        return new Binding(p.id, p.revision, actor.id(), p.repo, p.number, issue.id(),
                SnapshotHash.review(issue), actions);
    }
}
