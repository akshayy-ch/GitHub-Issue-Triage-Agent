package com.akshay.triageagent.observability;

import com.akshay.triageagent.PostgresFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

@Testcontainers
public class AccountingIT {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16.16")
            .withPassword(UUID.randomUUID().toString()).withReuse(false);

    @Test void aggregateAccounting() throws Exception {
        exercise(PostgresFixture.newDatabase(DB),DB.getUsername(),DB.getPassword());
    }

    public static void exercise(String url,String user,String password) throws Exception {
        var source=new DriverManagerDataSource(url,user,password);
        Flyway.configure().dataSource(source).load().migrate();
        var db=new JdbcTemplate(source);
        var manager=new DataSourceTransactionManager(source);
        var tx=new TransactionTemplate(manager);
        db.update("""
                INSERT INTO webhook_deliveries(delivery_id,event_type,repo_full_name,issue_number,payload_hash,payload_json)
                VALUES ('event','issues','fixture/test',1,repeat('a',64),'{}')
                """);
        db.update("""
                INSERT INTO triage_jobs(delivery_id,idempotency_key,issue_updated_at,lease_version)
                SELECT id,repeat('b',64),now(),2 FROM webhook_deliveries
                """);
        db.update("""
                INSERT INTO triage_runs(job_id,lease_version,issue_number,issue_title)
                SELECT id,2,1,'fixture' FROM triage_jobs
                """);
        String finish="UPDATE triage_runs SET status='COMPLETED',completed_at=now() WHERE lease_version=? AND status='RUNNING'";
        tx.executeWithoutResult(s -> {
            assertThat(db.update(finish,2)).isOne();
            s.setRollbackOnly();
        });
        assertThat(db.update(finish,1)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM operational_totals WHERE metric='runs'",Integer.class)).isZero();
        db.execute("ALTER TABLE operational_totals ADD CONSTRAINT fail_sample CHECK (metric<>'runs')");
        assertThatThrownBy(()->db.update(finish,2)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(db.queryForObject("SELECT status FROM triage_runs",String.class)).isEqualTo("RUNNING");
        db.execute("ALTER TABLE operational_totals DROP CONSTRAINT fail_sample");
        try (var pool=Executors.newFixedThreadPool(2)) {
            var start=new CyclicBarrier(2);
            Callable<Integer> commit=()->{ start.await(5,TimeUnit.SECONDS); return db.update(finish,2); };
            var first=pool.submit(commit);
            var second=pool.submit(commit);
            assertThat(first.get()+second.get()).isOne();
        }
        db.update("UPDATE triage_jobs SET status='SUCCEEDED'");
        db.update("""
                INSERT INTO model_invocations(run_id,turn,pricing_version,usd_per_million,reserved_input,
                    reserved_output,reserved_cost,accounted_cost,disposition,reserved_at)
                SELECT id,n,'fixture',1,10,5,0.100001,0.100001,'RESERVED',
                    CASE n WHEN 1 THEN now() ELSE now()-interval '2 days' END
                FROM triage_runs CROSS JOIN generate_series(1,2) n
                """);
        db.update("""
                UPDATE model_invocations SET disposition='OBSERVED',usage_json='{"prompt":7,"candidates":3}',
                    accounted_cost=0.110001 WHERE turn=1
                """);
        db.update("UPDATE model_invocations SET disposition='UNCERTAIN' WHERE turn=2");
        db.update("""
                INSERT INTO proposed_actions(job_id,run_id,draft_comment) SELECT job_id,id,'original' FROM triage_runs
                """);
        db.update("UPDATE proposed_actions SET draft_comment='edit'");
        db.update("UPDATE proposed_actions SET approval_status='APPROVED',final_comment='edit'");
        db.update("""
                INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json)
                SELECT id,'POST_COMMENT','test','{}' FROM proposed_actions
                """);
        db.update("UPDATE action_executions SET status='RETRY_WAIT',lease_version=1,error_class='RATE_LIMITED'");
        db.update("UPDATE action_executions SET status='SUCCEEDED',lease_version=2,error_class=NULL");
        db.update("UPDATE action_executions SET status='SUCCEEDED'");
        db.update("INSERT INTO operational_state(instance,role,signal,state,reading) VALUES(gen_random_uuid(),'worker','core','quota',0)");
        for (int replica=0;replica<2;replica++) {
            var registry=new SimpleMeterRegistry();
            var metrics=new OperationsMetrics(db,registry);
            var sample=metrics.refresh();
            assertThat(sample.daily()).isEqualByComparingTo("0.110001");
            assertThat(sample.values()).containsEntry("cost.",0.210002).containsEntry("tokens.in",7d)
                    .containsEntry("tokens.out",3d).containsEntry("tools..count",1d)
                    .containsEntry("model",0.5).containsEntry("edited.",1d).containsEntry("reviews.approved",1d)
                    .containsEntry("actions.post_comment:retried",1d).containsEntry("actions.post_comment:succeeded",1d)
                    .containsEntry("runs.completed:none",1d).containsEntry("latency.count",1d);
            assertThat(sample.values().get("p95")).isEqualTo(sample.values().get("latency"));
            assertThat(registry.get("github.rate_limit.remaining").tags("role","worker","resource","core").gauge().value()).isZero();
            assertThat(registry.get("github.rate_limit.remaining").tags("role","api","resource","core").gauge().value()).isNaN();
            var evaluator=new AlertEvaluator(db,manager,new BigDecimal("0.10"));
            evaluator.evaluate(sample,false);
            evaluator.evaluate(sample,null);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM alert_state WHERE opened",Integer.class)).isEqualTo(2);
    }
}
