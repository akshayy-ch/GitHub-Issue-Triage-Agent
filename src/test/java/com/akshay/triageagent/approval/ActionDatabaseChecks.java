package com.akshay.triageagent.approval;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import com.akshay.triageagent.agent.AgentFixtures;
import com.akshay.triageagent.approval.ActionStore.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.queue.RateLimitedException;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;

public final class ActionDatabaseChecks {
    private ActionDatabaseChecks() {}

    public static void exercise(ApplicationContext api, JdbcTemplate db, String scenario) throws Exception {
        var review = api.getBean(ReviewStore.class);
        var id = db.queryForObject("SELECT id FROM proposed_actions",UUID.class);
        var p = review.read("fixture/test",id,false);
        var selection = new Confirmations.Selection(List.of("bug"),scenario.equals("extra") ? "" : "Check");
        review.approve(p,new Reviewers.Reviewer(42,"user"),AgentFixtures.open(),selection,null);
        var manager = api.getBean(PlatformTransactionManager.class);
        var settings = api.getBean(QueueProperties.class);
        var store = new ActionStore(db,manager,new RepositoryProperties("fixture","test"),settings);
        var digest = db.queryForObject("SELECT approved_manifest_hash FROM proposed_actions",String.class);
        if (scenario.equals("repository")) {
            var other = new ActionStore(db,manager,new RepositoryProperties("other","test"),settings);
            assertThat(other.claim("wrong")).isNull();
            return;
        }
        if (scenario.equals("concurrency")) {
            try (var pool = Executors.newFixedThreadPool(2)) {
                var barrier = new CyclicBarrier(2);
                Callable<Lease> task = () -> { barrier.await(); return store.claim("one"); };
                var futures = pool.invokeAll(List.of(task,task));
                var claims = new ArrayList<Lease>();
                for (var f : futures) if (f.get()!=null) claims.add(f.get());
                if (claims.size()==1) claims.add(store.claim("two"));
                assertThat(claims).extracting(l -> l.target().id()).doesNotHaveDuplicates().hasSize(2);
                assertThat(store.claim("three")).isNull();
                var a = pool.submit(() -> store.finish(claims.getFirst(),null,null,null,null));
                var b = pool.submit(() -> store.finish(claims.getLast(),null,null,null,null));
                a.get(10,TimeUnit.SECONDS);
                b.get(10,TimeUnit.SECONDS);
                assertThat(status(db)).isEqualTo("EXECUTED");
            }
            return;
        }
        var first = store.claim("first");
        assertThat(store.load(first).manifest().hash()).isEqualTo(digest);
        var key = first.target().id();
        switch (scenario) {
            case "payload" -> db.update("UPDATE action_executions SET payload_json='{}' WHERE id=?",key);
            case "digest" -> db.update("UPDATE proposed_actions SET approved_manifest_hash=repeat('0',64)");
            case "missing" -> db.update("DELETE FROM action_executions WHERE id<>?",key);
            case "extra" -> db.update("""
                    INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json)
                    VALUES (?,'POST_COMMENT','unexpected','{}')
                    """,id);
            case "key" -> db.update("UPDATE action_executions SET execution_key='wrong' WHERE id=?",key);
            case "version" -> db.update("""
                    UPDATE action_executions SET payload_json=payload_json || '{"contentHashVersion":"v2"}'::jsonb
                    """);
            case "audit" -> db.update("UPDATE proposed_actions SET reviewed_by=NULL");
            case "parent" -> db.update("UPDATE proposed_actions SET approval_status='REJECTED'");
            case "identity" -> db.update("UPDATE triage_runs SET snapshot_json=snapshot_json-'id'");
            default -> {
                var second = store.claim("second");
                assertThat(store.load(second).manifest()).isEqualTo(store.load(first).manifest());
                if (scenario.equals("independent")) {
                    store.finish(first,"FATAL",null,null,null);
                    assertThat(store.load(second)).isNotNull();
                    store.finish(second,null,null,null,null);
                    assertThat(status(db)).isEqualTo("EXECUTION_FAILED");
                    return;
                }
                if (scenario.equals("stale")) {
                    store.finish(first,"STALE",null,null,null);
                    assertThat(store.load(second).stale()).isTrue();
                    store.finish(second,"FATAL",null,null,null);
                    assertThat(status(db)).isEqualTo("STALE");
                    assertThatThrownBy(() -> store.retry(second.target().id(),second.version())).isInstanceOf(ResponseStatusException.class);
                    return;
                }
                store.finish(second,null,null,null,null);
                switch (scenario) {
                    case "expiry" -> {
                        store.heartbeat(first);
                        db.update("UPDATE action_executions SET locked_until=clock_timestamp() WHERE id=?",key);
                        assertThatThrownBy(() -> store.heartbeat(first)).isInstanceOf(Lost.class);
                        assertThatThrownBy(() -> store.finish(first,null,null,null,null)).isInstanceOf(Lost.class);
                        assertThatThrownBy(() -> store.finish(first,"FATAL",null,null,null)).isInstanceOf(Lost.class);
                        store.recover();
                        var replacement = store.claim("new");
                        assertThat(replacement.attempt()).isEqualTo(2);
                        assertThat(replacement.version()).isEqualTo(2);
                        assertThatThrownBy(() -> store.load(first)).isInstanceOf(Lost.class);
                        return;
                    }
                    case "manual" -> {
                        store.finish(first,"FATAL",null,null,null);
                        assertThat(status(db)).isEqualTo("EXECUTION_FAILED");
                        try (var pool = Executors.newFixedThreadPool(2)) {
                            var a = pool.submit(() -> store.retry(key,first.version()));
                            var b = pool.submit(() -> store.retry(key,first.version()));
                            assertThat(a.get()).isEqualTo(b.get());
                        }
                        assertThat(status(db)).isEqualTo("APPROVED");
                        var next = store.claim("retry");
                        assertThat(next.version()).isEqualTo(2);
                        assertThat(next.attempt()).isOne();
                        assertThat(store.load(next).manifest().hash()).isEqualTo(digest);
                        store.finish(next,null,null,null,null);
                        assertThat(status(db)).isEqualTo("EXECUTED");
                    }
                    case "partial" -> {
                        store.finish(first,"STALE",null,null,null);
                        assertThat(status(db)).isEqualTo("STALE");
                        assertThatThrownBy(() -> store.retry(key,first.version())).isInstanceOf(ResponseStatusException.class);
                    }
                    default -> {
                        var lease = first;
                        boolean refund = scenario.equals("refund");
                        int total = refund ? 12 : scenario.equals("charged") ? 4 : 2;
                        for (int i=1;i<=total;i++) {
                            assertThat(lease.attempt()).isEqualTo(refund ? 1 : i);
                            store.finish(lease,refund ? "RATE_LIMITED" : total==4 ? "RETRYABLE" : "MALFORMED",
                                    null,null,refund ? new RateLimitedException(Instant.EPOCH) : null);
                            if (i<total) {
                                assertThat(store.claim("early")).isNull();
                                db.update("UPDATE action_executions SET next_run_at=clock_timestamp() WHERE id=?",key);
                                lease = store.claim("again");
                            }
                        }
                        assertThat(status(db)).isEqualTo("EXECUTION_FAILED");
                    }
                }
                assertThat(db.queryForObject("SELECT status FROM action_executions WHERE id=?",String.class,
                        second.target().id())).isEqualTo("SUCCEEDED");
                return;
            }
        }
        assertThatThrownBy(() -> store.load(first)).isInstanceOf(Integrity.class);
        store.finish(first,"INTEGRITY",null,null,null);
        assertThatThrownBy(() -> store.retry(key,first.version())).isInstanceOf(ResponseStatusException.class);
    }

    private static String status(JdbcTemplate db) {
        return db.queryForObject("SELECT approval_status FROM proposed_actions",String.class);
    }
}
