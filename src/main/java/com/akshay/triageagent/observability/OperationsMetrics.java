package com.akshay.triageagent.observability;

import java.util.*;
import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;
import io.micrometer.core.instrument.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** API replicas expose the same database series. Never add replica values. */
@Component
@Profile("api")
public final class OperationsMetrics {
    record Snapshot(Map<String,Double> values, BigDecimal daily, long captured) {
        boolean fresh() { return System.nanoTime()-captured < TimeUnit.SECONDS.toNanos(65); }
    }
    private volatile Snapshot current;
    private final JdbcTemplate reader;
    private final MeterRegistry registry;
    static final List<String> STATES = List.of("PENDING","PROCESSING","RETRY_WAIT","SKIPPED","SUCCEEDED","DEAD_LETTER");

    public OperationsMetrics(JdbcTemplate db, MeterRegistry registry) {
        this.registry = registry;
        reader = db.getDataSource()==null ? db : new JdbcTemplate(db.getDataSource());
        if (reader != db) reader.setQueryTimeout(3);
        for (String status : STATES)
            gauge("triage.queue.depth","job."+status,"status",status);
        gauge("triage.jobs.dead_letter","job.DEAD_LETTER");
        gauge("executor.jobs.dead_letter","dead");
        gauge("triage.queue.oldest_pending_seconds","age");
        gauge("executor.queue.oldest_pending_seconds","executorAge");
        gauge("triage.approval.oldest.seconds","review");
        gauge("triage.estimated.daily.usd","daily");
        gauge("triage.model.error.ratio","model");
        gauge("triage.run.p95.seconds","p95");
        for (String role : List.of("api","worker","executor"))
            for (String resource : List.of("core","search","other"))
                gauge("github.rate_limit.remaining",role+"."+resource,"role",role,"resource",resource);
        for (String result : List.of("approved","rejected","stale","conflict"))
            counter("triage.approvals","reviews."+result,"result",result);
        for (String outcome : List.of("awaiting_approval","needs_human","completed","failed","skipped","superseded"))
            for (String reason : List.of("none","completed","tool_cap","turn_cap","deadline","budget",
                    "lease_lost","model_error","repair_fallback"))
                counter("triage.runs","runs."+outcome+":"+reason,"outcome",outcome,"termination_reason",reason);
        for (String type : List.of("apply_labels","post_comment"))
            for (String result : List.of("succeeded","retried","dead_letter","stale"))
                counter("executor.actions","actions."+type+":"+result,"type",type,"result",result);
        counter("triage.cost.usd","cost.");
        counter("triage.draft.edited","edited.");
        distribution("triage.run.latency","latency",true);
        distribution("triage.tool.calls","tools.",false);
        for (String direction : List.of("in","out"))
            distribution("triage.tokens","tokens."+direction,false,"direction",direction);
    }

    private double value(String key) {
        var snapshot = current;
        if (snapshot==null || !snapshot.fresh()) return Double.NaN;
        return snapshot.values.getOrDefault(key,0d);
    }

    private void gauge(String name,String key,String... tags) {
        Gauge.builder(name,this,m -> m.value(key)).tags(tags).register(registry);
    }

    private void counter(String name,String key,String... tags) {
        FunctionCounter.builder(name,this,m -> m.value(key)).tags(tags).register(registry);
    }

    // Read-only cumulative measurements avoid replaying observations into process-local histograms.
    private void distribution(String name,String key,boolean timer,String... tags) {
        var builder = Meter.builder(name,timer ? Meter.Type.TIMER : Meter.Type.DISTRIBUTION_SUMMARY,List.of(
                new Measurement(() -> value(key+".count"),Statistic.COUNT),
                new Measurement(() -> value(key),timer ? Statistic.TOTAL_TIME : Statistic.TOTAL),
                new Measurement(() -> value(key+".max"),Statistic.MAX))).tags(tags);
        if (timer) builder.baseUnit("seconds");
        builder.register(registry);
    }

    Snapshot refresh() {
        var v = new HashMap<String,Double>();
        reader.query("SELECT metric,dimension,samples,amount,peak FROM operational_totals", rs -> {
            String key = rs.getString(1)+"."+rs.getString(2);
            v.put(key+".count",rs.getDouble(3));
            v.put(key,rs.getDouble(4));
            v.put(key+".max",rs.getDouble(5));
        });
        reader.query("SELECT status,count(*) FROM triage_jobs GROUP BY status", rs -> {
            v.put("job."+rs.getString(1),rs.getDouble(2));
        });
        reader.query("""
                SELECT DISTINCT ON (role,signal) role,signal,reading FROM operational_state
                WHERE signal IN ('core','search','other') AND observed_at>now()-interval '5 minutes'
                ORDER BY role,signal,observed_at DESC
                """,rs -> { v.put(rs.getString(1)+"."+rs.getString(2),
                        rs.getObject(3)==null ? Double.NaN : rs.getDouble(3)); });
        for (String role : List.of("api","worker","executor"))
            for (String resource : List.of("core","search","other")) v.putIfAbsent(role+"."+resource,Double.NaN);
        var row = reader.queryForMap("""
                SELECT (SELECT count(*) FROM action_executions WHERE status='DEAD_LETTER') AS dead,
                    (SELECT greatest(0,extract(epoch FROM now()-min(created_at))) FROM triage_jobs WHERE status='PENDING') age,
                    (SELECT greatest(0,extract(epoch FROM now()-min(created_at))) FROM action_executions WHERE status='PENDING') exec_age,
                    (SELECT greatest(0,extract(epoch FROM now()-min(created_at))) FROM proposed_actions
                        WHERE approval_status='PENDING_APPROVAL') review,
                    (SELECT coalesce(sum(accounted_cost),0) FROM model_invocations
                        WHERE reserved_at>=date_trunc('day',now(),'UTC') AND reserved_at<=now()) daily,
                    (SELECT count(*) FILTER (WHERE disposition IN ('MISSING','UNCERTAIN') OR http_status>=400 OR protocol_invalid)::numeric
                         /nullif(count(*),0) FROM model_invocations WHERE settled_at>now()-interval '15 minutes'
                         AND settled_at<=now() AND disposition NOT IN ('RESERVED','NOT_SENT')) model,
                    count(*) n, coalesce(sum(elapsed_seconds),0) total,coalesce(max(elapsed_seconds),0) peak,
                    percentile_cont(0.95) WITHIN GROUP (ORDER BY elapsed_seconds::double precision) p95
                FROM triage_jobs WHERE terminal_at>now()-interval '15 minutes' AND terminal_at<=now()
                """);
        row.forEach((k,x) -> v.put(switch(k) {
            case "exec_age" -> "executorAge";
            case "n" -> "latency.count";
            case "total" -> "latency";
            case "peak" -> "latency.max";
            default -> k;
        },x==null ? Double.NaN : ((Number)x).doubleValue()));
        var next = new Snapshot(Map.copyOf(v),(BigDecimal)row.get("daily"),System.nanoTime());
        current = next;
        return next;
    }
}
