package com.akshay.triageagent.observability;

import java.util.*;
import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.*;

public final class Correlation implements AutoCloseable {
    private final Map<String,String> previous = MDC.getCopyOfContextMap();
    public Correlation(Map<String,String> fields) { MDC.setContextMap(fields); }
    @Override public void close() { if (previous == null) MDC.clear(); else MDC.setContextMap(previous); }

    public static Map<String,String> proposal(JdbcTemplate db, UUID id, UUID execution) {
        var fields = new HashMap<String,String>();
        fields.put("proposalId",id.toString());
        if (execution!=null) fields.put("executionId",execution.toString());
        db.query("""
                SELECT p.issue_number,p.run_id,p.job_id,d.delivery_id,j.attempt_count
                FROM proposed_actions p JOIN webhook_deliveries d ON d.id=p.delivery_id
                JOIN triage_jobs j ON j.id=p.job_id WHERE p.id=?
                """, rs -> {
            fields.put("issueNumber",rs.getString(1));
            fields.put("runId",rs.getString(2));
            fields.put("jobId",rs.getString(3));
            fields.put("deliveryId", SafeLog.delivery(rs.getString(4)));
            if (execution==null) fields.put("attempt",rs.getString(5));
        },id);
        return fields;
    }

    public static void committed(String event, Map<String,String> context) {
        var snapshot = Map.copyOf(context);
        Runnable emit = () -> {
            try (var ignored = new Correlation(snapshot)) {
                LoggerFactory.getLogger(Correlation.class).info(event);
            } catch (RuntimeException ignored) { /* never retry committed work for logging */ }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { emit.run(); }
            });
        else emit.run();
    }
}
