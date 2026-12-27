package com.akshay.triageagent.approval;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.akshay.triageagent.agent.AgentFixtures;
import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.approval.Confirmations.Selection;
import com.akshay.triageagent.approval.Reviewers.Reviewer;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;

/** Called from DurableQueueIT with real M6 staging and the API transaction proxy. */
public final class ApprovalDatabaseChecks {
    private ApprovalDatabaseChecks() {}

    public static void exercise(ApplicationContext api, JdbcTemplate db, String scenario, Runnable staging)
            throws Exception {
        var store = api.getBean(ReviewStore.class);
        var actor = new Reviewer(3000000000L, "renamed");
        var issue = AgentFixtures.open();
        var actions = new Selection(List.of("bug"), "Check");
        String repo = "fixture/test";
        var id = db.queryForObject("SELECT id FROM proposed_actions", UUID.class);
        var p = store.read(repo, id, false);
        assertThat(store.page(repo, 0)).hasSize(1);
        assertThat(store.proposals(repo,0,"ALL","#"+p.number(),21)).hasSize(1);
        assertThat(store.proposals(repo,0,"EXECUTED","",21)).isEmpty();
        assertThat(store.proposals("other/repo",0,"ALL","",21)).isEmpty();
        assertThat(store.proposals(repo,1,"ALL","",21)).isEmpty();
        assertThat(store.activity(repo,0,5)).singleElement().satisfies(row ->
                assertThat(row).containsEntry("kind","Proposal").containsEntry("state","Created"));
        assertThat(store.activity("other/repo",0,5)).isEmpty();
        assertThat(store.counts(repo).get("pending")).isEqualTo(1L);
        assertThatThrownBy(() -> store.read("other/repo", id, false)).isInstanceOf(ResponseStatusException.class);
        Runnable approve = () -> store.approve(p, actor, issue, actions, null);
        Runnable reject = () -> store.reject(p, actor, "Declined");
        if ("rollback".equals(scenario)) {
            db.execute("ALTER TABLE action_executions ADD CONSTRAINT test_reject_comment CHECK (action_type <> 'POST_COMMENT')");
            try {
                assertThatThrownBy(approve::run).isInstanceOf(DataIntegrityViolationException.class);
                assertThat(store.read(repo,id,false)).isEqualTo(p);
                assertThat(store.executions(id)).isEmpty();
                assertThat(db.queryForObject("SELECT reviewed_at IS NULL AND approved_manifest_hash IS NULL FROM proposed_actions",
                        Boolean.class)).isTrue();
            } finally {
                db.execute("ALTER TABLE action_executions DROP CONSTRAINT test_reject_comment");
            }
            return;
        }
        if ("stale".equals(scenario)) {
            var changed = AgentFixtures.issue("Edited","body","open",issue.author(),"NONE");
            var tickets = api.getBean(Confirmations.class);
            var binding = ReviewStore.binding(p, actor, changed, actions);
            var first = tickets.issue(binding);
            assertThatThrownBy(() -> store.approve(p,actor,changed,actions,null)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> store.approve(p,actor,issue,actions,first)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> store.approve(p,actor,changed,actions,first)).isInstanceOf(ResponseStatusException.class);
            store.approve(p,actor,changed,actions,tickets.issue(binding));
            assertThat(store.executions(id)).hasSize(2);
            assertThat(db.queryForList("SELECT payload_json->>'approvedContentHash' FROM action_executions",String.class))
                    .containsOnly(SnapshotHash.content(changed));
            return;
        }
        Runnable left = scenario.equals("reject-reject") ? reject : approve;
        Runnable right = switch (scenario) {
            case "approve" -> approve;
            case "save" -> () -> store.save(p, actions);
            case "reject", "reject-reject" -> reject;
            case "stage" -> staging;
            default -> throw new AssertionError();
        };
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> decide(barrier, left));
            var b = pool.submit(() -> decide(barrier, right));
            int successes = a.get(10,TimeUnit.SECONDS) + b.get(10,TimeUnit.SECONDS);
            var result = store.read(repo,id,false);
            assertThat(result.revision()).isEqualTo(2);
            if (scenario.equals("stage")) {
                assertThat(result.status()).isIn("APPROVED","SUPERSEDED");
                assertThat(store.page(repo,0)).hasSize(1);
                assertThat(successes).isEqualTo(result.status().equals("APPROVED") ? 2 : 1);
            } else {
                assertThat(successes).isOne();
                if (scenario.equals("approve")) assertThat(result.status()).isEqualTo("APPROVED");
                if (scenario.equals("reject-reject")) assertThat(result.status()).isEqualTo("REJECTED");
                if (scenario.equals("reject")) assertThat(result.status()).isIn("REJECTED","APPROVED");
                if (scenario.equals("save")) assertThat(result.status()).isIn("PENDING_APPROVAL","APPROVED");
            }
            assertThatThrownBy(approve::run).isInstanceOf(ResponseStatusException.class);
            if (List.of("APPROVED","REJECTED").contains(result.status())) {
                assertThat(db.queryForObject("""
                        SELECT reviewed_by='renamed' AND reviewed_by_github_id=3000000000 AND reviewed_at IS NOT NULL
                        FROM proposed_actions WHERE id=?
                        """,Boolean.class,id)).isTrue();
                assertThatThrownBy(() -> store.save(result,actions)).isInstanceOf(ResponseStatusException.class);
            }
            if (result.status().equals("APPROVED")) {
                assertThat(result.labels()).containsExactly("bug");
                assertThat(result.comment()).isEqualTo("Check");
                var m = new ApprovedManifest(id,p.run(),2,repo,1,SnapshotHash.content(issue),result.labels(),result.comment());
                m.verify(db.queryForObject("SELECT approved_manifest_hash FROM proposed_actions WHERE id=?",String.class,id),
                        db.query("SELECT action_type,execution_key,payload_json::text FROM action_executions",
                                (rs,i) -> new ApprovedManifest.Execution(rs.getString(1),rs.getString(2),rs.getString(3))));
            } else assertThat(store.executions(id)).isEmpty();
        }
    }

    private static int decide(CyclicBarrier start, Runnable decision) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            decision.run();
            return 1;
        } catch (ResponseStatusException conflict) {
            assertThat(conflict.getStatusCode().value()).isEqualTo(409);
            return 0;
        }
    }
}
