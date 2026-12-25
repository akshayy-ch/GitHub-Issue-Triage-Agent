package com.akshay.triageagent.observability;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.GithubReader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.annotation.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods=false)
class Operations implements AutoCloseable {
    private final ScheduledExecutorService scheduler=Executors.newScheduledThreadPool(3,
            Thread.ofPlatform().daemon().name("operations-",0).factory());
    private final UUID instance=UUID.randomUUID();
    private final ObjectProvider<JdbcTemplate> databases;
    private final ObjectProvider<OperationsMetrics> metrics;
    private final ObjectProvider<PlatformTransactionManager> managers;
    private final ObjectProvider<GithubReader> readers;
    private final PollHealth polls;
    private final QuotaSnapshot quota;
    private final Environment env;
    private final String role;
    private final boolean enabled;
    private final boolean probe;
    private final long started=System.nanoTime();
    private volatile long lastRefresh;
    private record Status(boolean worker,boolean executor,boolean queue,boolean credential) {
        boolean healthy() { return worker && executor && queue && credential; }
    }
    private volatile Status status;
    private volatile boolean closing;
    private AlertEvaluator alerts;
    private final ReadCredentialHealth credential=new ReadCredentialHealth();

    Operations(ObjectProvider<JdbcTemplate> databases,ObjectProvider<OperationsMetrics> metrics,
               ObjectProvider<PlatformTransactionManager> managers,ObjectProvider<GithubReader> readers,
               PollHealth polls,QuotaSnapshot quota,Environment env,RuntimeProperties runtime) {
        this.databases=databases;
        this.metrics=metrics;
        this.managers=managers;
        this.readers=readers;
        this.polls=polls;
        this.quota=quota;
        this.env=env;
        role=runtime.role().name().toLowerCase(Locale.ROOT);
        enabled=env.getProperty("triage."+role+".enabled",Boolean.class,role.equals("worker"));
        probe=!role.equals("executor") && env.getProperty("triage.operations.probe",Boolean.class,true);
    }

    @Bean @Profile("api")
    HealthIndicator operationsHealthIndicator() { return indicator(Status::healthy); }

    @Bean @Profile("api")
    HealthIndicator workerPollingHealthIndicator() { return indicator(Status::worker); }

    @Bean @Profile("api")
    HealthIndicator executorPollingHealthIndicator() { return indicator(Status::executor); }

    @Bean @Profile("api")
    HealthIndicator pendingAgeHealthIndicator() { return indicator(Status::queue); }

    @Bean @Profile("api")
    HealthIndicator readCredentialHealthIndicator() { return indicator(Status::credential); }

    private HealthIndicator indicator(java.util.function.Predicate<Status> healthy) {
        return () -> {
            long now=System.nanoTime();
            if (closing) return Health.outOfService().build();
            if (now-started<PollHealth.DEADLINE) return Health.up().build();
            var current=status;
            return current!=null && healthy.test(current) && now-lastRefresh<TimeUnit.SECONDS.toNanos(45) ? Health.up().build() : Health.down().build();
        };
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (databases.getIfAvailable()==null) return;
        if (role.equals("api")) {
            if (env.getProperty("triage.operations.expected-workers",Integer.class,1)<0
                    || env.getProperty("triage.operations.expected-executors",Integer.class,0)<0
                    || env.getProperty("triage.operations.max-age-seconds",Long.class,600L)<1)
                throw new IllegalStateException("Invalid operations thresholds");
            alerts=new AlertEvaluator(databases.getObject(),managers.getObject(),
                    env.getProperty("triage.operations.daily-cap-usd",BigDecimal.class));
            schedule(this::refresh,0,30);
        }
        schedule(this::publish,0,5);
        if (probe) schedule(this::check,0,10);
    }

    private void schedule(Runnable work,int initial,int seconds) {
        scheduler.scheduleWithFixedDelay(() -> {
            try (var ignored=new Correlation(Map.of())) {
                if (!closing) work.run();
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(Operations.class).debug("snapshot_failed");
            }
        },initial,seconds,TimeUnit.SECONDS);
    }

    private void check() {
        String state=credential.check(() -> readers.getObject().checkQuota(),System::nanoTime);
        write("credential",state,null);
    }

    private void publish() {
        if (!role.equals("api")) {
            for (int i=0;i<(role.equals("executor") ? 2 : 1);i++)
                write("lane"+i,enabled ? polls.status(i,System.nanoTime()) : "disabled",null);
        }
        quota.pending.forEach((bucket,sample) -> {
            if (System.nanoTime()-sample.at()<TimeUnit.SECONDS.toNanos(30))
                write(bucket,"quota",sample.remaining()<0 ? null : sample.remaining());
            quota.pending.remove(bucket,sample);
        });
    }

    private void write(String name,String state,Long reading) {
        databases.getObject().update("""
                INSERT INTO operational_state(instance,role,signal,state,reading) VALUES (?,?,?,?,?)
                ON CONFLICT (instance,signal) DO UPDATE SET state=excluded.state,
                    reading=excluded.reading,observed_at=clock_timestamp()
                """,instance,role,name,state,reading);
    }

    private void refresh() {
        try {
            var db=databases.getObject();
            var snapshot=metrics.getObject().refresh();
            var fleet=db.queryForMap("""
                    WITH live AS (SELECT * FROM operational_state WHERE observed_at>now()-interval '30 seconds')
                    SELECT count(*) FILTER (WHERE role='worker' AND signal='lane0'
                            AND state NOT IN ('idle','saturated','disabled')) bad_worker,
                        count(*) FILTER (WHERE role='executor' AND signal LIKE 'lane%'
                            AND state NOT IN ('idle','saturated','disabled')) bad_executor,
                        count(*) FILTER (WHERE role='worker' AND signal='lane0' AND state IN ('idle','saturated')) workers,
                        (SELECT count(*) FROM (SELECT instance FROM live WHERE role='executor'
                            AND signal IN ('lane0','lane1') AND state IN ('idle','saturated')
                            GROUP BY instance HAVING count(*)=2) pairs) executors,
                        count(*) FILTER (WHERE signal='credential' AND state='invalid') invalid,
                        count(*) FILTER (WHERE signal='credential' AND state<>'healthy') unavailable,
                        count(*) FILTER (WHERE role='api' AND signal='credential') api_checks,
                        count(*) FILTER (WHERE role='worker' AND signal='credential') worker_checks
                    FROM live
                    """);
            int workers=env.getProperty("triage.operations.expected-workers",Integer.class,1);
            int executors=env.getProperty("triage.operations.expected-executors",Integer.class,0);
            Boolean invalid=Boolean.FALSE;
            if (probe) {
                if (count(fleet,"invalid")>0) invalid=true;
                else if (count(fleet,"unavailable")>0 || count(fleet,"api_checks")==0
                        || count(fleet,"worker_checks")<workers) invalid=null;
            } else invalid=null;
            status=new Status(count(fleet,"bad_worker")==0 && count(fleet,"workers")>=workers,
                    count(fleet,"bad_executor")==0 && count(fleet,"executors")>=executors,
                    snapshot.values().get("age")<env.getProperty("triage.operations.max-age-seconds",Long.class,600L),
                    !probe || Boolean.FALSE.equals(invalid));
            lastRefresh=System.nanoTime();
            alerts.evaluate(snapshot,invalid);
            db.update("""
                    DELETE FROM operational_state WHERE ctid IN (SELECT ctid FROM operational_state
                      WHERE observed_at<now()-interval '1 day' LIMIT 100 FOR UPDATE SKIP LOCKED)
                    """);
        } catch (RuntimeException unavailable) {
            status=null;
            alerts.unavailable();
        }
    }

    private long count(Map<String,Object> fleet,String key) { return ((Number)fleet.get(key)).longValue(); }

    @Override public void close() {
        closing=true;
        polls.stop();
        scheduler.shutdownNow();
        if (!role.equals("api") && enabled) {
            try { publish(); } catch (RuntimeException ignored) { /* stale rows age out */ }
        }
    }
}
