package com.akshay.triageagent.observability;

import java.math.BigDecimal;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

final class AlertEvaluator {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BigDecimal cap;
    private boolean unavailable;

    AlertEvaluator(JdbcTemplate db,PlatformTransactionManager manager,BigDecimal cap) {
        this.db=db;
        this.cap=cap;
        if (cap!=null && cap.signum()<=0) throw new IllegalArgumentException("Positive estimated daily cap required");
        tx=new TransactionTemplate(manager);
        tx.setTimeout(4);
    }

    static Map<String,Boolean> conditions(OperationsMetrics.Snapshot snapshot,BigDecimal cap,Boolean invalid) {
        var conditions=new TreeMap<String,Boolean>();
        var v=snapshot.values();
        conditions.put("jobs",v.getOrDefault("job.DEAD_LETTER",0d)>0);
        conditions.put("executions",v.get("dead")>0);
        conditions.put("age",v.get("age")>600);
        conditions.put("budget",cap==null ? null : snapshot.daily().compareTo(cap)>0);
        conditions.put("review",v.get("review")>259200);
        conditions.put("credential",invalid);
        conditions.put("model",Double.isNaN(v.get("model")) ? null : v.get("model")>0.20);
        return conditions;
    }

    static String transition(boolean open,boolean available,boolean due,Boolean active) {
        if (active==null) return available ? "unavailable" : null;
        if (active!=open) return active ? "opening" : "recovery";
        if (!available) return "restored";
        return open && due ? "reminder" : null;
    }

    void evaluate(OperationsMetrics.Snapshot snapshot,Boolean invalid) {
        var events = tx.execute(status -> {
            var result = new TreeMap<String,String>();
            if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(93501,9)",Boolean.class)))
                return result;
            conditions(snapshot,cap,invalid).forEach((key,active) -> {
                db.update("""
                        INSERT INTO alert_state VALUES (?,false,true,clock_timestamp())
                        ON CONFLICT DO NOTHING
                        """,key);
                var row = db.queryForMap("""
                        SELECT opened,available,notified_at<=now()-interval '1 hour' AS due
                        FROM alert_state WHERE condition_name=? FOR UPDATE
                        """,key);
                String event=transition((boolean)row.get("opened"),(boolean)row.get("available"),
                        (boolean)row.get("due"),active);
                if (event==null) return;
                db.update("""
                        UPDATE alert_state SET opened=coalesce(?,opened),available=?,notified_at=clock_timestamp()
                        WHERE condition_name=?
                        """,active,active!=null,key);
                result.put(key,event);
            });
            return result;
        });
        if (unavailable) notify("database","restored");
        unavailable=false;
        events.forEach(AlertEvaluator::notify);
    }

    void unavailable() {
        if (!unavailable) notify("database","unavailable");
        unavailable=true;
    }
    private static void notify(String name,String transition) {
        LoggerFactory.getLogger(AlertEvaluator.class).warn("alert={} state={}",name,transition);
    }
}
