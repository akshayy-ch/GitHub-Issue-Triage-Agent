package com.akshay.triageagent.approval;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import com.akshay.triageagent.observability.Correlation;

@Component
@Profile("api")
@ConditionalOnBooleanProperty(name="triage.retention.enabled")
final class RetentionJob implements AutoCloseable {
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("retention").factory());
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private record Candidate(UUID id,String repository,Integer issue,int revision,OffsetDateTime age) {}

    RetentionJob(JdbcTemplate db,PlatformTransactionManager manager) {
        this.db=db;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(5);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        var now=ZonedDateTime.now(ZoneOffset.UTC);
        var next=now.toLocalDate().atTime(2,0).atZone(ZoneOffset.UTC);
        if (!next.isAfter(now)) next=next.plusDays(1);
        timer.scheduleAtFixedRate(() -> {
            try (var ignored=new Correlation(Map.of())) {
                run(db.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC));
            } catch (RuntimeException unavailable) { warn(); }
        },Duration.between(now,next).toSeconds(),86400,TimeUnit.SECONDS);
    }

    void run(OffsetDateTime now) {
        scan(now,true);
        scan(now,false);
    }

    private void scan(OffsetDateTime now,boolean expiry) {
        String query=expiry ? """
                SELECT id,repository_key,issue_number,revision,created_at FROM proposed_actions
                WHERE approval_status='PENDING_APPROVAL' AND created_at<?
                  AND (created_at,id)>(?,?) ORDER BY created_at,id LIMIT 50
                """ : """
                SELECT id,repository_key,issue_number,0,received_at FROM webhook_deliveries d
                WHERE received_at<? AND (received_at,id)>(?,?)
                  AND (payload_json<>'{}'::jsonb OR EXISTS (
                      SELECT FROM triage_jobs j JOIN triage_runs r ON j.id=r.job_id WHERE j.delivery_id=d.id
                      AND r.completed_at<? AND (r.issue_body IS NOT NULL OR jsonb_exists(r.snapshot_json,'body')
                          OR EXISTS (SELECT FROM tool_invocations t WHERE t.run_id=r.id AND result_json IS NOT NULL))))
                ORDER BY received_at,id LIMIT 50
                """;
        OffsetDateTime age=OffsetDateTime.MIN;
        UUID id=new UUID(0,0);
        while (!Thread.currentThread().isInterrupted()) {
            Object[] parameters=expiry ? new Object[]{now.minusDays(14),age,id}
                    : new Object[]{now.minusDays(30),age,id,now.minusDays(90)};
            var page=tx.execute(s -> db.query(query,(rs,i) -> new Candidate(rs.getObject(1,UUID.class),
                    rs.getString(2),rs.getObject(3,Integer.class),rs.getInt(4),
                    rs.getObject(5,OffsetDateTime.class)),parameters));
            for (var candidate:page) {
                if (Thread.currentThread().isInterrupted()) return;
                try { tx.executeWithoutResult(s -> process(candidate,now,expiry)); }
                catch (RuntimeException contended) { warn(); }
                age=candidate.age;
                id=candidate.id;
            }
            if (page.size()<50) return;
        }
    }

    private void process(Candidate c,OffsetDateTime now,boolean expiry) {
        db.execute("SET LOCAL lock_timeout='250ms'");
        db.execute("SET LOCAL statement_timeout='3s'");
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(93501,10)",Boolean.class))) return;
        if (!expiry) {
            var states=db.queryForList("SELECT status FROM triage_jobs WHERE delivery_id=? ORDER BY id FOR UPDATE NOWAIT",
                    String.class,c.id);
            if (states.stream().anyMatch(s -> !Set.of("SUCCEEDED","SKIPPED").contains(s))) return;
        }
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))",
                Boolean.class,"triage-proposal:v1:"+c.repository+":"+c.issue))) return;
        if (expiry) {
            int rows=db.update("""
                    UPDATE proposed_actions p SET approval_status='STALE',revision=revision+1,
                        updated_at=clock_timestamp(),expired_at=clock_timestamp()
                    WHERE id=? AND revision=? AND approval_status='PENDING_APPROVAL' AND created_at<?
                      AND reviewed_at IS NULL AND reviewed_by IS NULL AND reviewed_by_github_id IS NULL
                      AND rejection_reason IS NULL AND approved_manifest_hash IS NULL AND final_labels IS NULL AND final_comment IS NULL
                      AND EXISTS (SELECT FROM triage_jobs WHERE id=p.job_id AND status='SUCCEEDED')
                      AND EXISTS (SELECT FROM triage_runs WHERE id=p.run_id AND completed_at IS NOT NULL
                          AND status IN ('AWAITING_APPROVAL','NEEDS_HUMAN'))
                      AND NOT EXISTS (SELECT FROM action_executions WHERE proposal_id=p.id)
                    """,c.id,c.revision,now.minusDays(14));
            if (rows==1) Correlation.committed("expired",Correlation.proposal(db,c.id,null));
            return;
        }
        if (db.queryForList("SELECT id FROM webhook_deliveries WHERE id=? AND received_at<? FOR UPDATE NOWAIT",
                c.id,now.minusDays(30)).isEmpty()) return;
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT FROM triage_jobs j LEFT JOIN triage_runs r ON r.job_id=j.id
                    LEFT JOIN proposed_actions p ON p.run_id=r.id
                    WHERE j.delivery_id=? AND (j.status NOT IN ('SUCCEEDED','SKIPPED')
                      OR r.status='RUNNING' OR (r.id IS NOT NULL AND r.completed_at IS NULL)
                      OR (r.status='AWAITING_APPROVAL' AND p.id IS NULL)
                      OR EXISTS (SELECT FROM model_invocations m WHERE m.run_id=r.id AND m.disposition='RESERVED')
                      OR p.approval_status IN ('PENDING_APPROVAL','APPROVED','EXECUTION_FAILED')
                      OR (p.approved_manifest_hash IS NOT NULL AND p.approval_status<>'EXECUTED')
                      OR EXISTS (SELECT FROM action_executions e WHERE e.proposal_id=p.id
                            AND (e.status<>'SUCCEEDED' OR e.error_class IN ('OUTCOME_UNKNOWN','RECONCILE','DISPATCHING')
                                OR e.last_error LIKE '%POSSIBLE%' OR e.last_error='CHECK_ONLY'))))
                """,Boolean.class,c.id))) return;
        db.update("UPDATE webhook_deliveries SET payload_json='{}' WHERE id=? AND payload_json<>'{}'::jsonb",c.id);
        var runs=db.queryForList("""
                SELECT r.id FROM triage_runs r JOIN triage_jobs j ON r.job_id=j.id
                WHERE j.delivery_id=? AND r.completed_at<? AND (r.issue_body IS NOT NULL OR jsonb_exists(r.snapshot_json,'body')
                  OR EXISTS (SELECT FROM tool_invocations WHERE run_id=r.id AND result_json IS NOT NULL))
                ORDER BY r.id LIMIT 50 FOR UPDATE OF r NOWAIT
                """,UUID.class,c.id,now.minusDays(90));
        for (var run:runs) {
            db.update("""
                    UPDATE triage_runs SET issue_body=NULL,snapshot_json=CASE WHEN jsonb_typeof(snapshot_json)='object'
                        THEN snapshot_json-'body' ELSE snapshot_json END WHERE id=?
                    """,run);
            db.update("""
                    UPDATE tool_invocations SET result_json=NULL WHERE id IN
                        (SELECT id FROM tool_invocations WHERE run_id=? AND result_json IS NOT NULL
                         ORDER BY id LIMIT 50 FOR UPDATE NOWAIT)
                    """,run);
        }
    }

    private static void warn() { org.slf4j.LoggerFactory.getLogger(RetentionJob.class).warn("retention_failed"); }
    @Override public void close() { timer.shutdownNow(); }
}
