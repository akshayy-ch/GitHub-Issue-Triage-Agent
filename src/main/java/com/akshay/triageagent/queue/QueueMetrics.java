package com.akshay.triageagent.queue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

final class QueueMetrics {
    private static final List<String> STATES = List.of("PENDING", "RETRY_WAIT", "PROCESSING",
            "DEAD_LETTER", "SUCCEEDED", "SKIPPED");
    private final JdbcTemplate reader;
    private volatile Map<String, Double> snapshot = Map.of();

    QueueMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        reader = new JdbcTemplate(jdbc.getDataSource());
        reader.setQueryTimeout(2);
        for (String status : STATES) {
            Gauge.builder("triage.queue.depth", this, m -> m.value(status))
                    .tag("status", status).register(registry);
        }
        Gauge.builder("triage.queue.oldest.pending.seconds", this, m -> m.value("age")).register(registry);
    }

    private double value(String key) {
        return snapshot.getOrDefault(key, Double.NaN);
    }

    void refresh() {
        Map<String, Double> values = new HashMap<>();
        STATES.forEach(status -> values.put(status, 0d));
        values.put("age", 0d);
        try {
            reader.query("""
                    SELECT status,count(*),greatest(0,extract(epoch FROM statement_timestamp()-min(created_at)))
                    FROM triage_jobs GROUP BY status
                    """, rs -> {
                String status = rs.getString(1);
                values.put(status, rs.getDouble(2));
                if ("PENDING".equals(status)) {
                    values.put("age", rs.getDouble(3));
                }
            });
            snapshot = Map.copyOf(values);
        } catch (DataAccessException unavailable) {
            snapshot = Map.of();
        }
    }
}
