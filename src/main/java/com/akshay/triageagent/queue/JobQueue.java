package com.akshay.triageagent.queue;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.akshay.triageagent.config.QueueProperties;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.SpringBootVersion;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class JobQueue {
    // Read the installed artifacts' manifest metadata without constructing a model or provider.
    static final String BOOT_VERSION = SpringBootVersion.getVersion();
    static final String AI_VERSION = ChatModel.class.getPackage().getImplementationVersion();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final long leaseMillis;
    private final int throttleLimit;

    JobQueue(JdbcTemplate jdbc, PlatformTransactionManager manager, QueueProperties queue, WorkerProperties worker) {
        this.jdbc = jdbc;
        leaseMillis = queue.leaseDuration().toMillis();
        throttleLimit = worker.throttleClaimLimit();
        if (queue.heartbeatInterval().toMillis() < 1 || queue.heartbeatInterval().toMillis() >= leaseMillis
                || leaseMillis > 86_400_000) {
            throw new IllegalArgumentException("Require 1ms <= heartbeat < lease <= 1 day at millisecond precision");
        }
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(8);
    }

    private <T> T transaction(Supplier<T> operation) {
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            jdbc.execute("SET LOCAL statement_timeout = '5s'");
            return operation.get();
        });
    }

    Optional<JobContext> claim(String owner) {
        return claim(owner, () -> false);
    }

    Optional<JobContext> claim(String owner, BooleanSupplier stopping) {
        return transaction(() -> {
            if (stopping.getAsBoolean()) {
                return Optional.empty();
            }
            var result = jdbc.query("""
                UPDATE triage_jobs j SET status='PROCESSING', attempt_count=attempt_count+1,
                    lease_version=lease_version+1, locked_by=?,
                    locked_until=clock_timestamp()+? * interval '1 millisecond',
                    last_heartbeat_at=clock_timestamp(), updated_at=clock_timestamp()
                WHERE j.id=(SELECT id FROM triage_jobs WHERE status IN ('PENDING','RETRY_WAIT')
                    AND next_run_at <= statement_timestamp() AND attempt_count < max_attempts
                    ORDER BY created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING j.id,j.delivery_id,j.lease_version,j.attempt_count,j.max_attempts,
                    (SELECT issue_number FROM webhook_deliveries WHERE id=j.delivery_id),
                    (SELECT repository_key FROM webhook_deliveries WHERE id=j.delivery_id),
                    (SELECT delivery_id FROM webhook_deliveries WHERE id=j.delivery_id)
                """, (rs, n) -> new JobContext(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getLong(3), rs.getInt(4), rs.getInt(5), rs.getObject(6, Integer.class), rs.getString(7),
                new JobContext.Cancellation(rs.getString(8))), owner, leaseMillis).stream().findFirst();
            if (result.isPresent() && stopping.getAsBoolean()) {
                throw new java.util.concurrent.CancellationException();
            }
            return result;
        });
    }

    // A predicate evaluated before FOR UPDATE waits can be stale even if the blocker made no change.
    private void lock(JobContext job) {
        job.check();
        if (jdbc.queryForList("SELECT id FROM triage_jobs WHERE id=? FOR UPDATE",
                UUID.class, job.jobId()).isEmpty()) {
            throw new LostLeaseException();
        }
    }

    private static final String LIVE = """
            WHERE id=? AND lease_version=? AND status='PROCESSING' AND locked_until > clock_timestamp()
            """;

    void verify(JobContext job) {
        job.check();
        if (jdbc.queryForList("SELECT id FROM triage_jobs " + LIVE,
                UUID.class, job.jobId(), job.leaseVersion()).isEmpty()) {
            throw new LostLeaseException();
        }
    }

    <T> T guarded(JobContext job, Supplier<T> writes) {
        return transaction(() -> {
            lock(job);
            verify(job);
            T result = writes.get();
            verify(job);
            return result;
        });
    }

    void finalizeAgent(JobContext job, String skip, Runnable writes) {
        transaction(() -> {
            lock(job);
            verify(job);
            writes.run();
            job.check();
            int rows = jdbc.update("""
                    UPDATE triage_jobs SET status=?, skip_reason=?, locked_by=NULL, locked_until=NULL,
                        last_heartbeat_at=NULL, last_error=NULL, error_class=NULL, updated_at=clock_timestamp()
                    """ + LIVE, skip == null ? "SUCCEEDED" : "SKIPPED", skip, job.jobId(), job.leaseVersion());
            if (rows != 1) throw new LostLeaseException();
            job.check();
            return rows;
        });
    }

    void heartbeat(JobContext job) {
        transaction(() -> {
            lock(job);
            int rows = jdbc.update("""
                    UPDATE triage_jobs SET locked_until=clock_timestamp()+? * interval '1 millisecond',
                        last_heartbeat_at=clock_timestamp(), updated_at=clock_timestamp()
                    """ + LIVE, leaseMillis, job.jobId(), job.leaseVersion());
            if (rows != 1) {
                throw new LostLeaseException();
            }
            job.check();
            return rows;
        });
    }

    UUID startRun(JobContext job) {
        return transaction(() -> {
            lock(job);
            verify(job);
            UUID id = jdbc.queryForObject("""
                    INSERT INTO triage_runs(job_id,lease_version,issue_number,issue_title,prompt_version,
                        spring_boot_version,spring_ai_version,started_at)
                    VALUES (?,?,?,'Synthetic M3 queue exercise','M3-FAKE',?,?,clock_timestamp()) RETURNING id
                    """, UUID.class, job.jobId(), job.leaseVersion(), job.issueNumber(), BOOT_VERSION, AI_VERSION);
            verify(job);
            return id;
        });
    }

    void complete(JobContext job, Runnable databaseWrites) {
        finish(job, null, databaseWrites);
    }

    void fail(JobContext job, Exception failure) {
        if (failure instanceof LostLeaseException lost) {
            throw lost;
        }
        finish(job, java.util.Objects.requireNonNull(failure), () -> {});
    }

    private void finish(JobContext job, Exception failure, Runnable databaseWrites) {
        boolean throttle = failure instanceof RateLimitedException;
        boolean refund = throttle && job.leaseVersion() < throttleLimit;
        boolean terminal = failure instanceof FatalException || (throttle && !refund)
                || (!refund && job.attempt() >= job.maxAttempts());
        String status = failure == null ? "SUCCEEDED" : terminal ? "DEAD_LETTER" : "RETRY_WAIT";
        String diagnostic = failure == null ? null : throttle ? "RATE_LIMITED"
                : failure instanceof FatalException ? "FATAL" : "RETRYABLE";
        Instant retryAt = failure instanceof RateLimitedException limit ? limit.retryAt() : null;
        int delay = RetryPolicy.delayMillis(job.attempt());
        transaction(() -> {
            lock(job);
            verify(job);
            String reason = failure instanceof com.akshay.triageagent.agent.RunLimit limit
                    ? limit.reason() : "MODEL_ERROR";
            jdbc.update("""
                    UPDATE triage_runs SET status=?, termination_reason=CASE WHEN model_name IS NULL THEN ? ELSE ? END,
                        latency_ms=CASE WHEN model_name IS NOT NULL THEN
                            greatest(0,extract(epoch FROM clock_timestamp()-started_at)*1000)::bigint ELSE latency_ms END,
                        error=?, completed_at=clock_timestamp()
                    WHERE job_id=? AND lease_version=? AND status='RUNNING'
                    """, failure == null ? "COMPLETED" : "FAILED", failure == null ? "COMPLETED" : null, reason,
                    diagnostic, job.jobId(), job.leaseVersion());
            databaseWrites.run();
            job.check();
            // The job row is locked and fenced. Only consecutive unguided refunds advance the delay.
            int minutes = 0;
            String detail = failure instanceof SnapshotFailure malformed ? malformed.category() : diagnostic;
            if (failure instanceof RepositoryMismatch) detail="REPOSITORY_MISMATCH";
            if (failure instanceof com.akshay.triageagent.agent.ProviderFailure provider) detail=provider.kind().name();
            if (refund && failure instanceof RateLimitedException limit && limit.unguided()) {
                String previous = jdbc.queryForObject("SELECT last_error FROM triage_jobs WHERE id=?",
                        String.class, job.jobId());
                minutes = RetryPolicy.fallbackMinutes(previous);
                detail = "RATE_LIMITED_" + minutes;
            }
            int rows = jdbc.update("""
                    UPDATE triage_jobs SET status=?, attempt_count=attempt_count-?,
                        locked_by=NULL, locked_until=NULL, last_heartbeat_at=NULL,
                        updated_at=statement_timestamp(), last_error=?, error_class=?,
                        next_run_at=CASE WHEN ?>0 THEN statement_timestamp()+? * interval '1 minute'
                            WHEN ? THEN greatest(statement_timestamp()+interval '10 seconds',
                            least(?::timestamptz,statement_timestamp()+interval '24 hours'))
                            WHEN ? THEN statement_timestamp()+? * interval '1 millisecond' ELSE next_run_at END
                    """ + LIVE, status, refund ? 1 : 0, detail, diagnostic, minutes, minutes, refund,
                    retryAt == null ? null : Timestamp.from(retryAt), "RETRY_WAIT".equals(status),
                    delay, job.jobId(), job.leaseVersion());
            if (rows != 1) {
                throw new LostLeaseException();
            }
            return rows;
        });
    }

    static final String EXPIRED = "locked_until <= statement_timestamp()";

    int recover() {
        return transaction(() -> {
            var recovered = jdbc.queryForList("""
                WITH candidates AS (
                    SELECT id FROM triage_jobs
                    WHERE (status='PROCESSING' AND %s)
                       OR (status IN ('PENDING','RETRY_WAIT') AND attempt_count >= max_attempts)
                    ORDER BY locked_until NULLS LAST,id LIMIT 50 FOR UPDATE SKIP LOCKED
                ), recovered AS (
                    UPDATE triage_jobs j SET
                        status=CASE WHEN attempt_count >= max_attempts THEN 'DEAD_LETTER' ELSE 'RETRY_WAIT' END,
                        last_error=CASE WHEN status='PROCESSING' THEN 'LEASE_EXPIRED' ELSE 'EXHAUSTED' END,
                        error_class='RETRYABLE', next_run_at=statement_timestamp(), updated_at=statement_timestamp(),
                        locked_by=NULL, locked_until=NULL, last_heartbeat_at=NULL
                    FROM candidates c WHERE j.id=c.id RETURNING j.id,j.lease_version,j.delivery_id,j.attempt_count
                ), finalized AS (
                    UPDATE triage_runs r SET status='FAILED', termination_reason='LEASE_LOST',
                        completed_at=clock_timestamp(), error='LEASE_LOST'
                    FROM recovered j WHERE r.job_id=j.id AND r.lease_version=j.lease_version AND r.status='RUNNING'
                    RETURNING r.id,r.job_id
                ) SELECT j.id,j.lease_version,j.attempt_count,d.delivery_id,d.issue_number,f.id AS run_id
                  FROM recovered j JOIN webhook_deliveries d ON d.id=j.delivery_id
                  LEFT JOIN finalized f ON f.job_id=j.id
                """.formatted(EXPIRED));
            for (var row:recovered) {
                var fields=new java.util.HashMap<String,String>();
                fields.put("jobId",row.get("id").toString());
                fields.put("deliveryId",com.akshay.triageagent.observability.SafeLog.delivery((String)row.get("delivery_id")));
                fields.put("attempt",row.get("attempt_count").toString());
                fields.put("generation",row.get("lease_version").toString());
                if (row.get("issue_number")!=null) fields.put("issueNumber",row.get("issue_number").toString());
                if (row.get("run_id")!=null) fields.put("runId",row.get("run_id").toString());
                com.akshay.triageagent.observability.Correlation.committed("recovery",fields);
            }
            return recovered.size();
        });
    }
}
