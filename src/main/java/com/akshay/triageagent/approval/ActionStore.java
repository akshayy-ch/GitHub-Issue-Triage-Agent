package com.akshay.triageagent.approval;

import java.sql.Timestamp;
import java.util.*;
import java.util.function.Function;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.config.QueueProperties;
import com.akshay.triageagent.config.RepositoryProperties;
import com.akshay.triageagent.queue.*;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@org.springframework.context.annotation.Lazy
@Profile({"api","executor"})
final class ActionStore {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ActionStore.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String repo;
    private final long duration;

    ActionStore(JdbcTemplate db, PlatformTransactionManager manager, RepositoryProperties repository, QueueProperties q) {
        this.db = db;
        tx = new TransactionTemplate(manager);
        tx.setTimeout(10);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        repo = repository.fullName().toLowerCase(Locale.ROOT);
        duration = Math.max(1, q.leaseDuration().toMillis());
    }

    record Target(UUID parent, int number, UUID id, UUID run, UUID job, String delivery) {
        Target(UUID parent,int number,UUID id) { this(parent,number,id,null,null,null); }

        Map<String,String> context() {
            var fields=new HashMap<String,String>();
            fields.put("issueNumber",Integer.toString(number));
            fields.put("proposalId",parent.toString());
            fields.put("executionId",id.toString());
            if (run!=null) fields.put("runId",run.toString());
            if (job!=null) fields.put("jobId",job.toString());
            if (delivery!=null) fields.put("deliveryId",delivery);
            return fields;
        }
    }
    record Lease(Target target, long version, String owner, int attempt, int max, String previous) {
        boolean readOnly() { return "CHECK_ONLY".equals(previous); }
        boolean possible() { return previous!=null && previous.contains("POSSIBLE"); }
    }
    record Work(ApprovedManifest manifest, long issueId, String type, String sha, String evidence, boolean stale) {}
    static final class Integrity extends RuntimeException {}
    static final class Lost extends RuntimeException {}

    private static final String LIVE = """
             WHERE id=? AND lease_version=? AND locked_by=? AND status='PROCESSING'
               AND locked_until>clock_timestamp()
            """;

    private List<Target> targets(String condition, Object... args) {
        return db.query("""
                SELECT p.id,p.issue_number,e.id,p.run_id,p.job_id,
                    (SELECT d.delivery_id FROM webhook_deliveries d WHERE d.id=p.delivery_id)
                FROM proposed_actions p JOIN action_executions e ON e.proposal_id=p.id
                WHERE p.repository_key=? AND
                """ + condition, (r,i) -> new Target(r.getObject(1,UUID.class),r.getInt(2),r.getObject(3,UUID.class),
                        r.getObject(4,UUID.class),r.getObject(5,UUID.class),
                        com.akshay.triageagent.observability.SafeLog.delivery(r.getString(6))), args);
    }

    // Discovery is advisory. Recheck identity and eligibility after acquiring locks.
    private boolean lock(Target t, boolean skip) {
        String key = "triage-proposal:v1:" + repo + ":" + t.number;
        if (skip) {
            if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))",
                    Boolean.class,key))) return false;
        } else db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",key);
        String suffix = skip ? " SKIP LOCKED" : "";
        if (db.queryForList("""
                SELECT id FROM proposed_actions WHERE id=? AND repository_key=? AND issue_number=? FOR UPDATE
                """ + suffix,t.parent,repo,t.number).isEmpty()) return false;
        return db.queryForList("SELECT id FROM action_executions WHERE proposal_id=? ORDER BY id FOR UPDATE" + suffix,
                UUID.class,t.parent).contains(t.id);
    }

    private <T> T owned(Lease l, Function<Target,T> op) {
        return tx.execute(s -> {
            if (!lock(l.target,false) || db.queryForList("SELECT id FROM action_executions" + LIVE,
                    l.target.id,l.version,l.owner).isEmpty()) throw new Lost();
            return op.apply(l.target);
        });
    }

    private static final String DUE = """
            status IN ('PENDING','RETRY_WAIT') AND next_run_at<=statement_timestamp()
            AND ((error_class='RECONCILE' AND action_type='POST_COMMENT' AND last_error='CHECK_ONLY')
              OR (error_class IS DISTINCT FROM 'RECONCILE' AND last_error IS DISTINCT FROM 'CHECK_ONLY'
                  AND attempt_count<max_attempts))
            """;

    Map<String,String> context(Lease lease) {
        var fields = lease.target.context();
        fields.put("attempt",Integer.toString(lease.attempt));
        fields.put("generation",Long.toString(lease.version));
        return fields;
    }

    Lease claim(String owner) {
        for (var t : targets("e." + DUE + " ORDER BY next_run_at,e.id LIMIT 32",repo)) {
            Lease lease = tx.execute(s -> {
                if (!lock(t,true)) return null;
                return db.query("""
                        UPDATE action_executions SET status='PROCESSING',attempt_count=attempt_count+
                        CASE WHEN error_class='RECONCILE' THEN 0 ELSE 1 END,
                        lease_version=lease_version+1,locked_by=?,locked_until=clock_timestamp()+?*interval '1 ms',
                        last_heartbeat_at=clock_timestamp(), updated_at=clock_timestamp() WHERE id=? AND
                        """ + DUE + " RETURNING lease_version,attempt_count,max_attempts,last_error",
                        (r,i) -> new Lease(t,r.getLong(1),owner,r.getInt(2),r.getInt(3),r.getString(4)),
                        owner,duration,t.id).stream().findFirst().orElse(null);
            });
            if (lease != null) {
                com.akshay.triageagent.observability.Correlation.committed("claim",context(lease));
                return lease;
            }
        }
        return null;
    }

    void heartbeat(Lease l) {
        owned(l,t -> {
            if (db.update("""
                    UPDATE action_executions SET last_heartbeat_at=clock_timestamp(),
                    locked_until=clock_timestamp()+?*interval '1 ms',updated_at=clock_timestamp()
                    """ + LIVE,duration,t.id,l.version,l.owner)!=1) throw new Lost();
            return true;
        });
    }

    Work load(Lease l) {
        return owned(l,t -> {
            var work = verify(t);
            if (db.queryForList("SELECT id FROM action_executions" + LIVE,t.id,l.version,l.owner).isEmpty())
                throw new Lost();
            return work;
        });
    }

    // Commit intent before the HTTP call. A crash from here on cannot prove absence.
    void armPost(Lease l, Work expected) {
        owned(l,t -> {
            var current = verify(t);
            if (current.stale()) throw new Stale();
            if (l.readOnly() || !current.equals(expected) || !"POST_COMMENT".equals(current.type()))
                throw new Integrity();
            if (db.update("""
                    UPDATE action_executions SET error_class='DISPATCHING',updated_at=clock_timestamp()
                    """ + LIVE + " AND error_class IS DISTINCT FROM 'RECONCILE'",
                    t.id,l.version,l.owner)!=1) throw new Lost();
            return true;
        });
    }

    static final class Stale extends RuntimeException {}

    private Work verify(Target t) {
        var p = db.queryForMap("""
                SELECT p.run_id,p.revision,p.final_labels,p.final_comment,p.approved_manifest_hash,p.approval_status,
                  r.snapshot_json->>'id' AS stable_id,r.commit_sha,p.evidence_json::text AS evidence,
                  (p.reviewed_at IS NOT NULL AND p.reviewed_by_github_id>0 AND p.reviewed_by ~ '^[a-zA-Z0-9][a-zA-Z0-9_-]{0,38}$'
                   AND p.rejection_reason IS NULL AND r.status IN ('AWAITING_APPROVAL','NEEDS_HUMAN')
                   AND r.completed_at IS NOT NULL AND p.job_id=r.job_id
                   AND jsonb_typeof(r.snapshot_json->'id')='number'
                   AND r.snapshot_json->>'number'=p.issue_number::text
                   AND p.issue_number=r.issue_number) AS valid
                FROM proposed_actions p JOIN triage_runs r ON r.id=p.run_id WHERE p.id=? FOR SHARE OF r
                """,t.parent);
        var rows = db.queryForList("""
                SELECT id,action_type,execution_key,payload_json::text AS payload,error_class,status
                FROM action_executions WHERE proposal_id=?
                """,t.parent);
        try {
            String status = (String)p.get("approval_status");
            boolean stale = "STALE".equals(status) || rows.stream().anyMatch(r -> "DEAD_LETTER".equals(r.get("status"))
                    && "STALE".equals(r.get("error_class")));
            boolean failed = rows.stream().anyMatch(r -> "DEAD_LETTER".equals(r.get("status")));
            if (!stale && failed != "EXECUTION_FAILED".equals(status)) throw new Integrity();
            if (!Boolean.TRUE.equals(p.get("valid")) || !Set.of("APPROVED","EXECUTION_FAILED","STALE").contains(status)
                    || stale != status.equals("STALE")) throw new Integrity();
            var current = rows.stream().filter(r -> t.id.equals(r.get("id"))).findFirst().orElseThrow();
            var hash = Json.parse((String)current.get("payload"),65536).path("approvedContentHash").asString("");
            var manifest = new ApprovedManifest(t.parent,(UUID)p.get("run_id"),(int)p.get("revision"),repo,
                    t.number,hash,List.of((String[])((java.sql.Array)p.get("final_labels")).getArray()),
                    (String)p.get("final_comment"));
            manifest.verify((String)p.get("approved_manifest_hash"),rows.stream().map(r ->
                    new ApprovedManifest.Execution((String)r.get("action_type"),(String)r.get("execution_key"),
                            (String)r.get("payload"))).toList());
            long stable = Long.parseLong((String)p.get("stable_id"));
            if (stable<=0) throw new Integrity();
            return new Work(manifest,stable,(String)current.get("action_type"),(String)p.get("commit_sha"),
                    (String)p.get("evidence"),stale);
        } catch (RuntimeException | java.sql.SQLException invalid) { throw new Integrity(); }
    }

    private void aggregate(Target t) {
        var changed = db.queryForList("""
                WITH result AS (SELECT CASE
                  WHEN bool_or(status='DEAD_LETTER' AND error_class='STALE') THEN 'STALE'
                  WHEN bool_or(status='DEAD_LETTER') THEN 'EXECUTION_FAILED'
                  WHEN bool_and(status='SUCCEEDED') THEN 'EXECUTED' ELSE 'APPROVED' END AS state
                  FROM action_executions WHERE proposal_id=?)
                UPDATE proposed_actions SET approval_status=result.state,updated_at=clock_timestamp() FROM result
                WHERE id=? AND approval_status IN ('APPROVED','EXECUTION_FAILED') AND approval_status<>result.state
                RETURNING approval_status
                """,String.class,t.parent,t.parent);
        if (!changed.isEmpty()) com.akshay.triageagent.observability.Correlation.committed("rollup",
                com.akshay.triageagent.observability.Correlation.proposal(db,t.parent,null));
    }

    void recover() {
        for (var t : targets("""
                ((e.status='PROCESSING' AND locked_until<=statement_timestamp())
                 OR (e.status IN ('PENDING','RETRY_WAIT') AND error_class IS DISTINCT FROM 'RECONCILE'
                     AND last_error IS DISTINCT FROM 'CHECK_ONLY' AND attempt_count>=max_attempts))
                 ORDER BY locked_until,e.id LIMIT 32
                """,repo)) {
            tx.executeWithoutResult(s -> {
                if (!lock(t,true)) return;
                int count = db.update("""
                        UPDATE action_executions SET
                        status=CASE WHEN attempt_count>=max_attempts OR error_class='RECONCILE' OR last_error='CHECK_ONLY'
                            THEN 'DEAD_LETTER' ELSE 'RETRY_WAIT' END,
                        locked_by=NULL,locked_until=NULL,last_heartbeat_at=NULL,
                        error_class=CASE WHEN error_class='RECONCILE' OR last_error='CHECK_ONLY' OR (attempt_count>=max_attempts
                            AND (error_class='DISPATCHING' OR last_error LIKE '%POSSIBLE%'))
                            THEN 'OUTCOME_UNKNOWN' ELSE 'EXPIRED' END,
                        last_error='EXPIRED' ||
                            CASE WHEN last_error LIKE '%MALFORMED%' THEN ':MALFORMED' ELSE '' END ||
                            CASE WHEN error_class IN ('DISPATCHING','RECONCILE') OR last_error='CHECK_ONLY' OR last_error LIKE '%POSSIBLE%'
                                 THEN ':POSSIBLE' ELSE '' END,
                        next_run_at=clock_timestamp(),updated_at=clock_timestamp()
                        WHERE id=? AND ((status='PROCESSING' AND locked_until<=clock_timestamp())
                        OR (status IN ('PENDING','RETRY_WAIT') AND error_class IS DISTINCT FROM 'RECONCILE'
                     AND last_error IS DISTINCT FROM 'CHECK_ONLY' AND attempt_count>=max_attempts))
                        """,t.id);
                if (count==1) {
                    aggregate(t);
                    com.akshay.triageagent.observability.Correlation.committed("recovery",
                            t.context());
                }
            });
        }
    }

    void finish(Lease l, String error, String note, String url, RateLimitedException limit) {
        // Only a direct throttle can refund a claim. Guidance from a later read
        // must never extend the retry budget of a possibly successful POST.
        boolean refund = "RATE_LIMITED".equals(error) && !l.readOnly() && limit!=null && l.version<12;
        boolean malformed = l.previous!=null && l.previous.contains("MALFORMED");
        boolean retry = refund || !l.readOnly() && l.attempt<l.max && ("RETRYABLE".equals(error)
                || "MALFORMED".equals(error) && !malformed);
        String status = error==null ? "SUCCEEDED" : retry ? "RETRY_WAIT" : "DEAD_LETTER";
        int minutes = limit!=null && limit.unguided()
                ? RetryPolicy.fallbackMinutes(l.previous==null ? null : l.previous.split(":")[0]) : 0;
        boolean possible = l.possible() || "POSSIBLE".equals(note) || l.readOnly();
        String classification = error!=null && possible && !retry ? "OUTCOME_UNKNOWN" : error;
        String throttle = minutes>0 ? "RATE_LIMITED_"+minutes : "RATE_LIMITED";
        String reason = limit==null ? error : "RATE_LIMITED".equals(error) ? throttle : throttle+":"+error;
        String diagnostic = error==null ? note : reason
                + (malformed && !"MALFORMED".equals(error) ? ":MALFORMED" : "")
                + (possible ? ":POSSIBLE" : "");
        owned(l,t -> {
            if (db.update("""
                    UPDATE action_executions SET status=?,error_class=?,last_error=?,external_ref=?,
                    attempt_count=attempt_count-?,locked_by=NULL,locked_until=NULL,last_heartbeat_at=NULL,
                    updated_at=clock_timestamp(),next_run_at=CASE
                      WHEN ?>0 THEN statement_timestamp()+?*interval '1 minute'
                      WHEN ? THEN greatest(statement_timestamp()+interval '10 seconds',
                        least(statement_timestamp()+interval '24 hours',?::timestamptz))
                      ELSE statement_timestamp()+?*interval '1 ms' END
                    """ + LIVE,status,classification,diagnostic,url,refund?1:0,minutes,minutes,limit!=null,
                    limit==null ? null : Timestamp.from(limit.retryAt()),RetryPolicy.delayMillis(l.attempt),
                    t.id,l.version,l.owner)!=1) throw new Lost();
            // A previously uncertain comment can discover stale content itself.
            if ("STALE".equals(error) && possible) db.update("""
                    UPDATE proposed_actions SET approval_status='STALE',updated_at=clock_timestamp()
                    WHERE id=? AND approval_status IN ('APPROVED','EXECUTION_FAILED')
                    """,t.parent);
            aggregate(t);
            return true;
        });
        LOG.info("event=outcome execution={} status={} reason={} retry={} refunded={}",
                l.target.id,status,classification,retry,refund);
    }

    UUID retry(UUID id, long generation) { return schedule(id,generation,false); }
    UUID reconcile(UUID id, long generation) { return schedule(id,generation,true); }

    private UUID schedule(UUID id, long generation, boolean readOnly) {
        var t = targets("e.id=?",repo,id).stream().findFirst().orElseThrow(ReviewStore::conflict);
        return tx.execute(s -> {
            if (!lock(t,false)) throw ReviewStore.conflict();
            try {
                Work w = verify(t);
                if (readOnly ? !"POST_COMMENT".equals(w.type) : w.stale) throw new Integrity();
            } catch (Integrity invalid) { throw ReviewStore.conflict(); }
            int count = db.update(readOnly ? """
                    UPDATE action_executions SET status='PENDING',
                    next_run_at=CASE WHEN starts_with(last_error,'RATE_LIMITED')
                        THEN greatest(next_run_at,clock_timestamp()) ELSE clock_timestamp() END,
                    updated_at=clock_timestamp(),error_class='RECONCILE',last_error='CHECK_ONLY'
                    WHERE id=? AND lease_version=? AND status='DEAD_LETTER'
                    AND action_type='POST_COMMENT' AND error_class='OUTCOME_UNKNOWN'
                    """ : """
                    UPDATE action_executions SET status='PENDING',attempt_count=0,
                    next_run_at=CASE WHEN starts_with(last_error,'RATE_LIMITED')
                        THEN greatest(next_run_at,clock_timestamp()) ELSE clock_timestamp() END,
                    updated_at=clock_timestamp(),error_class=NULL,last_error=NULL
                    WHERE id=? AND lease_version=? AND status='DEAD_LETTER'
                    AND last_error IS DISTINCT FROM 'CHECK_ONLY'
                    AND error_class IN ('FATAL','RETRYABLE','RATE_LIMITED','EXPIRED','MALFORMED','CONFLICT','ISSUE_UNAVAILABLE')
                    """,id,generation);
            if (count==0) {
                // A duplicate click on the same still-pending generation is harmless.
                if (db.queryForList("""
                        SELECT id FROM action_executions WHERE id=? AND lease_version=? AND status='PENDING'
                        AND CASE WHEN ? THEN error_class='RECONCILE' AND last_error='CHECK_ONLY'
                                 ELSE error_class IS NULL AND last_error IS NULL END
                        """,id,generation,readOnly).isEmpty()) throw ReviewStore.conflict();
            } else {
                aggregate(t);
                com.akshay.triageagent.observability.Correlation.committed("manual_schedule",
                        t.context());
            }
            return t.parent;
        });
    }
}
