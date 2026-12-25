package com.akshay.triageagent.approval;

import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.akshay.triageagent.PostgresFixture;
import static org.assertj.core.api.Assertions.*;

@Testcontainers
class RetentionIT {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16.16")
            .withPassword(UUID.randomUUID().toString()).withReuse(false);

    @Test void populatedUpgradeAndRetention() throws Exception {
        exercise(PostgresFixture.newDatabase(DB),DB.getUsername(),DB.getPassword());
    }

    static void exercise(String url,String user,String password) throws Exception {
        var source=new DriverManagerDataSource(url,user,password);
        var db=new JdbcTemplate(source);
        var manager=new DataSourceTransactionManager(source);
        var tx=new TransactionTemplate(manager);
        Flyway.configure().dataSource(source).target("10").load().migrate();
        OffsetDateTime now=OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
        db.update("""
                INSERT INTO webhook_deliveries(delivery_id,event_type,repo_full_name,issue_number,payload_hash,payload_json,received_at)
                SELECT n::text,'issues','fixture/test',n,repeat('a',64),'{"sensitive":true}',
                    CASE WHEN n=3 THEN ? ELSE ? END FROM generate_series(1,5) n
                """,now.minusDays(30),now.minusDays(110));
        db.update("""
                INSERT INTO triage_jobs(delivery_id,idempotency_key,issue_updated_at,status,lease_version)
                SELECT id,repeat(md5(id::text),2),received_at,CASE WHEN issue_number=4 THEN 'DEAD_LETTER'
                    ELSE 'SUCCEEDED' END,1 FROM webhook_deliveries
                """);
        db.update("""
                INSERT INTO triage_runs(job_id,lease_version,issue_number,issue_title,issue_body,status,
                    started_at,completed_at,snapshot_json,replay_hash)
                SELECT j.id,1,d.issue_number,'title','body','AWAITING_APPROVAL',d.received_at,
                    CASE WHEN d.issue_number=3 THEN ? ELSE ? END,
                    jsonb_build_object('body','body','id',10,'number',d.issue_number),repeat('b',64)
                FROM triage_jobs j JOIN webhook_deliveries d ON j.delivery_id=d.id
                """,now.minusDays(1),now.minusDays(100));
        db.update("""
                INSERT INTO tool_invocations(run_id,step_index,tool_name,success,result_json)
                SELECT id,1,'tool',true,'{"data":1}' FROM triage_runs
                """);
        db.update("""
                INSERT INTO proposed_actions(run_id,job_id,approval_status,created_at)
                SELECT id,job_id,CASE issue_number WHEN 2 THEN 'EXECUTION_FAILED'
                    WHEN 3 THEN 'REJECTED' ELSE 'PENDING_APPROVAL' END,? FROM triage_runs
                """,now.minusDays(16));
        db.update("""
                INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json,status,error_class)
                SELECT id,'POST_COMMENT','preserve','{"marker":true}','DEAD_LETTER','OUTCOME_UNKNOWN'
                FROM proposed_actions WHERE issue_number=2
                """);
        db.update("""
                INSERT INTO model_invocations(run_id,turn,pricing_version,usd_per_million,reserved_input,
                    reserved_output,reserved_cost,accounted_cost,disposition)
                SELECT id,1,'fixture',1,10,5,0.1,0.1,'MISSING' FROM triage_runs WHERE issue_number=1
                """);
        assertThat(Flyway.configure().dataSource(source).load().migrate().migrationsExecuted).isEqualTo(2);
        assertThat(db.queryForObject("SELECT reserved_at IS NULL AND settled_at IS NULL FROM model_invocations",
                Boolean.class)).isTrue();
        var frozen=db.queryForMap("SELECT * FROM action_executions");
        try (var retention=new RetentionJob(db,manager)) {
            // A concurrent review owns the exact issue key. Other candidates must still progress.
            tx.executeWithoutResult(s -> {
                db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('triage-proposal:v1:fixture/test:5',0))");
                retention.run(now);
                assertThat(db.queryForObject("SELECT approval_status FROM proposed_actions WHERE issue_number=5",
                        String.class)).isEqualTo("PENDING_APPROVAL");
                db.update("""
                        UPDATE proposed_actions SET approval_status='APPROVED',revision=revision+1,
                          reviewed_by='reviewer',reviewed_by_github_id=42,reviewed_at=clock_timestamp(),
                          approved_manifest_hash=repeat('c',64) WHERE issue_number=5
                        """);
            });
            retention.run(now);
            assertThat(db.queryForList("SELECT issue_number FROM webhook_deliveries WHERE payload_json='{}'",Integer.class))
                    .containsExactly(1);
            assertThat(db.queryForList("SELECT issue_number FROM triage_runs WHERE issue_body IS NULL",Integer.class))
                    .containsExactly(1);
            assertThat(db.queryForObject("""
                    SELECT snapshot_json='{"id":10,"number":1}'::jsonb AND replay_hash=repeat('b',64)
                    AND status='AWAITING_APPROVAL' FROM triage_runs WHERE issue_number=1
                    """,Boolean.class)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM tool_invocations WHERE result_json IS NULL",Integer.class)).isOne();
            assertThat(db.queryForObject("""
                    SELECT approval_status='STALE' AND revision=2 AND reviewed_by IS NULL AND expired_at IS NOT NULL
                    FROM proposed_actions WHERE issue_number=1
                    """,Boolean.class)).isTrue();
            assertThat(db.queryForMap("SELECT * FROM action_executions")).isEqualTo(frozen);
            assertThat(db.queryForObject("""
                    SELECT approval_status='APPROVED' AND reviewed_by_github_id=42 AND approved_manifest_hash=repeat('c',64)
                    FROM proposed_actions WHERE issue_number=5
                    """,Boolean.class)).isTrue();
            assertThatThrownBy(() -> db.update("UPDATE webhook_deliveries SET received_at=now()"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
    }
}
