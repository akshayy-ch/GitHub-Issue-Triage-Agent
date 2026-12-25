package com.akshay.triageagent.webhook;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.HexFormat;
import java.util.UUID;

import com.akshay.triageagent.config.QueueProperties;
import com.akshay.triageagent.config.RepositoryProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("api")
public class EnqueueService {
    enum Result { ENQUEUED, DUPLICATE_DELIVERY, REPLAY_SUSPECTED, DUPLICATE_ACTIVE_JOB }

    private final JdbcTemplate jdbc;
    private final RepositoryProperties repository;
    private final QueueProperties queue;

    public EnqueueService(JdbcTemplate jdbc, RepositoryProperties repository, QueueProperties queue) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.queue = queue;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 6)
    public Result enqueue(String deliveryId, String event, IssueEvent issue, byte[] body) {
        byte[] digest = IngestionKeys.sha256().digest(body);
        String hash = HexFormat.of().formatHex(digest);
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        jdbc.execute("SET LOCAL statement_timeout = '4s'");
        jdbc.query("SELECT pg_advisory_xact_lock(?)", (rs, row) -> true, IngestionKeys.replayLock(digest));

        // Separate READ COMMITTED statements see the previous lock holder's commit, including terminal jobs.
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT FROM webhook_deliveries WHERE delivery_id = ?)", Boolean.class, deliveryId))) {
            return Result.DUPLICATE_DELIVERY;
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM webhook_deliveries
                    WHERE payload_hash = ? AND received_at > statement_timestamp() - interval '10 minutes')
                """, Boolean.class, hash))) {
            return Result.REPLAY_SUSPECTED;
        }

        List<UUID> deliveries;
        try {
            deliveries = jdbc.queryForList("""
                    INSERT INTO webhook_deliveries
                        (delivery_id, event_type, action, repo_full_name, issue_number, payload_hash, payload_json, received_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, statement_timestamp())
                    ON CONFLICT (delivery_id) DO NOTHING RETURNING id
                    """, UUID.class, deliveryId, event, issue.action(), repository.fullName(), issue.number(), hash,
                    new String(body, StandardCharsets.UTF_8));
        } catch (DataAccessException failure) {
            // JSONB cannot represent e.g. an escaped NUL, unpaired surrogate or out-of-range numeric.
            if (failure.getMostSpecificCause() instanceof SQLException sql
                    && ("22P05".equals(sql.getSQLState()) || "22P02".equals(sql.getSQLState())
                    || "22003".equals(sql.getSQLState()))) {
                throw new IssueEvent.InvalidPayload();
            }
            throw failure;
        }
        if (deliveries.isEmpty()) {
            return Result.DUPLICATE_DELIVERY;
        }

        String key = IngestionKeys.job(repository.fullName(), issue.number(), issue.action(), issue.updatedAt());
        var inserted = jdbc.queryForList("""
                INSERT INTO triage_jobs (delivery_id, idempotency_key, issue_updated_at, max_attempts)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (idempotency_key) WHERE status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT')
                DO NOTHING RETURNING id
                """, UUID.class, deliveries.getFirst(), key, Timestamp.from(issue.updatedAt()), queue.maxAttempts());
        if (!inserted.isEmpty()) {
            com.akshay.triageagent.observability.Correlation.committed("enqueued",java.util.Map.of(
                    "deliveryId",com.akshay.triageagent.observability.SafeLog.delivery(deliveryId),
                    "issueNumber",Integer.toString(issue.number()),"jobId",inserted.getFirst().toString()));
        }
        return !inserted.isEmpty() ? Result.ENQUEUED : Result.DUPLICATE_ACTIVE_JOB;
    }
}
