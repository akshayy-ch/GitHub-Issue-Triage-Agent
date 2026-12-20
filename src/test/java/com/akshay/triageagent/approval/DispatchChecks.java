package com.akshay.triageagent.approval;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.akshay.triageagent.agent.AgentFixtures;
import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.approval.ActionStore.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.LoopbackWriter;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.*;

/** Runs inside DurableQueueIT after real M6 staging, on its disposable PostgreSQL database. */
public final class DispatchChecks {
    private static final String ISSUE = "/repos/fixture/test/issues/1";
    private static final String COMMENTS = ISSUE+"/comments";
    private static final String HISTORY = COMMENTS+"?per_page=100&page=1";
    private static final String LABELS = "/repos/fixture/test/labels?per_page=100&page=1";
    private static final String BUG = """
            [{"id":1,"name":"bug","color":"abcdef","description":null}]
            """;
    private static final String SNAPSHOT = """
            {"id":10,"number":1,"title":"A title","body":"body","state":"open","labels":[],
             "user":{"id":42,"login":"user","type":"User"},"author_association":"NONE",
             "updated_at":"2026-01-01T00:00:00Z","html_url":"https://github.com/fixture/test/issues/1"}
            """;
    private static final String REFERENCE = "https://github.com/fixture/test/issues/1#issuecomment-9";
    private final JdbcTemplate db;
    private final ActionStore store;
    private final WireMockServer server;
    private final ActionExecutor executor;
    private final String scenario;
    private final UUID id;
    private final Lease lease;
    private final Lease sibling;
    private final String body;
    private final String posted;
    private final boolean labels;
    private volatile Runnable afterPost = () -> {};
    private volatile Runnable beforeIssueResponse = () -> {};

    public static void exercise(ApplicationContext api, JdbcTemplate db, String scenario) throws Exception {
        var checks = new DispatchChecks(api,db,scenario);
        try (var executor = checks.executor) {
            checks.run();
        } finally { checks.server.stop(); }
    }

    private DispatchChecks(ApplicationContext api, JdbcTemplate db, String scenario) {
        this.db = db;
        this.scenario = scenario;
        var repo = new RepositoryProperties("fixture","test");
        var settings = api.getBean(QueueProperties.class);
        store = new ActionStore(db,api.getBean(PlatformTransactionManager.class),repo,settings);
        var review = api.getBean(ReviewStore.class);
        var parent = db.queryForObject("SELECT id FROM proposed_actions",UUID.class);
        var proposal = review.read(repo.fullName(),parent,false);
        String comment = scenario.equals("sanitize") ? "@other" : "Check";
        review.approve(proposal,new Reviewers.Reviewer(42,"user"),AgentFixtures.open(),
                new Confirmations.Selection(scenario.equals("extra") ? List.of() : List.of("bug"),comment),null);
        labels = Set.of("title","body","closed","exclusive","labels","successThenStale","generation").contains(scenario);
        id = db.queryForObject("SELECT id FROM action_executions WHERE action_type=?",UUID.class,
                labels ? "APPLY_LABELS" : "POST_COMMENT");
        db.update("UPDATE action_executions SET next_run_at=clock_timestamp()-interval '1 hour' WHERE id=?",id);
        if (Set.of("malformed","oversize","incorrect","timeout","crash","checkExpiry","staleCheck",
                "emptyCheck","checkAccount","checkIntegrity").contains(scenario)) {
            db.update("UPDATE action_executions SET attempt_count=3,lease_version=3 WHERE id=?",id);
        }
        lease = store.claim("dispatch");
        assertThat(lease.target().id()).isEqualTo(id);
        sibling = store.claim("sibling");
        body = comment+"\n\n"+store.load(lease).manifest().marker();
        posted = Json.encode(Map.of("id",9,"body",body,"user",Map.of("id",20,"login","executor"),
                "updated_at","2026-01-01T00:00:00Z"));
        server = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort()
                .extensions(new ResponseDefinitionTransformerV2() {
                    public String getName() { return "before-issue-response"; }
                    public ResponseDefinition transform(ServeEvent event) {
                        if (COMMENTS.equals(event.getRequest().getUrl())) afterPost.run();
                        if (ISSUE.equals(event.getRequest().getUrl())) beforeIssueResponse.run();
                        return event.getResponseDefinition();
                    }
                }));
        server.start();
        executor = new ActionExecutor(store,LoopbackWriter.create(server.port(),repo),AgentFixtures.LIMITS,settings,
                new CredentialProperties(null,null,"synthetic-executor",null,null,null),repo,
                new MockEnvironment().withProperty("triage.agent.exclusive-label-groups[0]","bug,feature"),20);
    }

    private void run() throws Exception {
        String issue = SNAPSHOT;
        server.stubFor(get("/user").willReturn(okJson("{\"id\":20}")));
        server.stubFor(get(HISTORY).willReturn(okJson("[]")));
        server.stubFor(get(ISSUE).willReturn(okJson(issue)));
        server.stubFor(get(LABELS).inScenario("labels").whenScenarioStateIs("Started")
                .willSetStateTo("listed").willReturn(okJson(BUG)));
        server.stubFor(post(ISSUE+"/labels").willReturn(okJson(BUG)));
        server.stubFor(post(COMMENTS).willReturn(okJson(posted)));
        String expected = "INTEGRITY";
        switch (scenario) {
            case "payload" -> db.update("UPDATE action_executions SET payload_json='{}' WHERE id=?",id);
            case "hash" -> db.update("UPDATE proposed_actions SET approved_manifest_hash=repeat('0',64)");
            case "missing" -> db.update("DELETE FROM action_executions WHERE id<>?",id);
            case "extra" -> db.update("""
                    INSERT INTO action_executions(proposal_id,action_type,execution_key,payload_json)
                    SELECT id,'APPLY_LABELS','extra','{}' FROM proposed_actions
                    """);
            case "invalid" -> db.update("UPDATE proposed_actions SET approval_status='REJECTED'");
            case "sanitize" -> { /* Approved fixture intentionally violates sanitizer fixed point. */ }
            case "account" -> {
                server.stubFor(get("/user").willReturn(okJson("{\"id\":21}")));
                expected = "FATAL";
            }
            case "title","body","closed","exclusive" -> {
                String changed = switch (scenario) {
                    case "title" -> issue.replace("A title","Edited title");
                    case "body" -> issue.replace(":\"body\"",":\"edited body\"");
                    case "closed" -> issue.replace("\"open\"","\"closed\"");
                    default -> issue.replace("\"labels\":[]","\"labels\":"+BUG.replace("bug","feature"));
                };
                assertThat(changed).isNotEqualTo(issue);
                server.stubFor(get(ISSUE).inScenario("labels").whenScenarioStateIs("listed").willReturn(okJson(changed)));
                expected = scenario.equals("exclusive") ? "CONFLICT" : "STALE";
            }
            case "404","410" -> {
                server.stubFor(get(ISSUE).willReturn(aResponse().withStatus(Integer.parseInt(scenario))));
                expected = "ISSUE_UNAVAILABLE";
            }
            case "pagination" -> {
                server.stubFor(get(HISTORY).willReturn(okJson("[]").withHeader("Link","invalid")));
                expected = "MALFORMED";
            }
            case "lease" -> beforeIssueResponse = this::expire;
            case "sibling" -> {
                beforeIssueResponse = () -> store.finish(sibling,"STALE",null,null,null);
                expected = "STALE";
            }
            case "siblingLock" -> { lockedSibling(); return; }
            case "generation" -> { generation(); return; }
            case "successThenStale","labels","comment" -> {
                execute(lease);
                exactPost();
                assertThat(value("status")).isEqualTo("SUCCEEDED");
                if (!labels) assertThat(value("external_ref")).isEqualTo(REFERENCE);
                var completed = db.queryForMap("SELECT * FROM action_executions WHERE id=?",id);
                boolean stale = scenario.equals("successThenStale");
                store.finish(sibling,stale?"STALE":null,null,null,null);
                assertThat(parent()).isEqualTo(stale?"STALE":"EXECUTED");
                assertThat(db.queryForMap("SELECT * FROM action_executions WHERE id=?",id)).isEqualTo(completed);
                return;
            }
            case "declined" -> {
                server.stubFor(post(COMMENTS).willReturn(aResponse().withStatus(403)));
                execute(lease);
                exactPost();
                failed("FATAL","EXECUTION_FAILED");
                return;
            }
            default -> { ambiguity(); return; }
        }
        execute(lease);
        noPost();
        if (scenario.equals("lease")) {
            assertThat(value("status")).isEqualTo("PROCESSING");
            store.recover();
            assertThat(value("status")).isEqualTo("RETRY_WAIT");
            assertThat(parent()).isEqualTo("APPROVED");
        } else if (scenario.equals("pagination")) {
            assertThat(value("status")).isEqualTo("RETRY_WAIT");
            assertThat(value("error_class")).isEqualTo(expected);
            assertThat(parent()).isEqualTo("APPROVED");
        } else {
            failed(expected,scenario.equals("invalid")?"REJECTED":expected.equals("STALE")?"STALE":"EXECUTION_FAILED");
            if (expected.equals("ISSUE_UNAVAILABLE")) {
                assertThat(store.load(sibling).stale()).isFalse();
                store.finish(sibling,null,null,null,null);
                failed(expected,"EXECUTION_FAILED");
                noPost();
            }
        }
    }

    private void ambiguity() {
        boolean stale = scenario.equals("staleCheck");
        if (!stale) store.finish(sibling,null,null,null,null);
        if (Set.of("malformed","oversize","incorrect","timeout","malformedHistory","unknownThenStale").contains(scenario)) {
            var response = switch (scenario) {
                case "oversize" -> okJson("x".repeat(2097153));
                case "incorrect" -> okJson(posted.replace("Check","Changed"));
                case "timeout" -> okJson(posted).withFixedDelay(4500);
                default -> okJson("{");
            };
            server.stubFor(post(COMMENTS).willReturn(response));
            execute(lease);
            exactPost();
            if (scenario.equals("malformedHistory") || scenario.equals("unknownThenStale")) {
                assertThat(value("status")).isEqualTo("RETRY_WAIT");
                db.update("UPDATE action_executions SET next_run_at=clock_timestamp() WHERE id=?",id);
                if (scenario.equals("unknownThenStale")) {
                    server.stubFor(get(ISSUE).willReturn(okJson(SNAPSHOT.replace("A title","New title"))));
                } else server.stubFor(get(HISTORY).willReturn(okJson("{")));
                execute(store.claim("again"));
                exactPost();
            }
        } else if (scenario.equals("crash")) {
            afterPost = this::expire;
            assertThatThrownBy(() -> execute(lease)).isInstanceOf(Lost.class);
            exactPost();
            assertThat(value("error_class")).isEqualTo("DISPATCHING");
            store.recover();
        } else {
            store.armPost(lease,store.load(lease));
            assertThat(value("error_class")).isEqualTo("DISPATCHING");
            expire();
            store.recover();
            noPost();
        }
        String state = scenario.equals("unknownThenStale") ? "STALE" : "EXECUTION_FAILED";
        failed("OUTCOME_UNKNOWN",state);
        if (stale) {
            store.finish(sibling,"STALE",null,null,null);
            state = "STALE";
            failed("OUTCOME_UNKNOWN",state);
        }
        long version = Long.parseLong(value("lease_version"));
        int attempts = Integer.parseInt(value("attempt_count"));
        if (!Set.of("malformedHistory","unknownThenStale").contains(scenario)) assertThat(attempts).isEqualTo(4);
        assertThatThrownBy(() -> store.retry(id,version)).isInstanceOf(ResponseStatusException.class);
        store.reconcile(id,version);
        store.recover();
        var check = store.claim("read-only");
        assertThat(check.readOnly()).isTrue();
        assertThat(check.version()).isEqualTo(version+1);
        assertThat(check.attempt()).isEqualTo(attempts);
        var beforeCheck = db.queryForMap("SELECT * FROM action_executions WHERE id<>?",id);
        server.resetRequests();
        if (scenario.equals("checkExpiry")) {
            expire();
            store.recover();
        } else {
            if (!scenario.equals("emptyCheck")) server.stubFor(get(HISTORY).willReturn(okJson("["+posted+"]")));
            if (scenario.equals("checkAccount")) server.stubFor(get("/user").willReturn(okJson("{\"id\":99}")));
            if (scenario.equals("checkIntegrity")) db.update("UPDATE action_executions SET payload_json='{}' WHERE id=?",id);
            execute(check);
        }
        noPost();
        if (Set.of("emptyCheck","checkExpiry","checkAccount","checkIntegrity").contains(scenario)) {
            failed("OUTCOME_UNKNOWN",state);
        } else {
            assertThat(value("status")).isEqualTo("SUCCEEDED");
            assertThat(value("external_ref")).isEqualTo(REFERENCE);
            assertThat(parent()).isEqualTo(state.equals("STALE") ? "STALE" : "EXECUTED");
        }
        assertThat(db.queryForMap("SELECT * FROM action_executions WHERE id<>?",id)).isEqualTo(beforeCheck);
        assertThat(store.claim("no-loop")).isNull();
        assertThat(value("attempt_count")).isEqualTo(Integer.toString(attempts));
        assertThat(db.queryForObject("SELECT status FROM action_executions WHERE id<>?",String.class,id))
                .isEqualTo(stale?"DEAD_LETTER":"SUCCEEDED");
    }

    private void generation() {
        store.finish(sibling,null,null,null,null);
        store.finish(lease,"FATAL",null,null,null);
        store.retry(id,lease.version());
        var next = store.claim("next");
        store.finish(next,"FATAL",null,null,null);
        assertThatThrownBy(() -> store.retry(id,lease.version())).isInstanceOf(ResponseStatusException.class);
        failed("FATAL","EXECUTION_FAILED");
        assertThat(value("lease_version")).isEqualTo("2");
        assertThat(value("attempt_count")).isEqualTo("1");
        noPost();
    }

    private void lockedSibling() throws Exception {
        try (var c = db.getDataSource().getConnection(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            c.setAutoCommit(false);
            try (var statement = c.createStatement()) {
                var result = statement.executeQuery("SELECT pg_backend_pid() FROM action_executions WHERE action_type='APPLY_LABELS' FOR UPDATE");
                assertThat(result.next()).isTrue();
                int pid = result.getInt(1);
                var future = pool.submit(() -> execute(lease));
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                try {
                    while (!db.queryForObject("SELECT EXISTS(SELECT FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))",
                            Boolean.class,pid)) {
                        if (System.nanoTime()>deadline) fail("authorization never waited for sibling lock");
                    }
                    assertThat(future.isDone()).isFalse();
                    statement.executeUpdate("UPDATE action_executions SET payload_json='{}' WHERE action_type='APPLY_LABELS'");
                    c.commit();
                } finally { c.rollback(); }
                future.get(10,TimeUnit.SECONDS);
                noPost();
                failed("INTEGRITY","EXECUTION_FAILED");
            }
        }
    }

    private void execute(Lease l) { executor.execute(l,new AtomicBoolean()); }
    private void expire() { db.update("UPDATE action_executions SET locked_until=clock_timestamp() WHERE id=?",id); }
    private void noPost() { server.verify(0,postRequestedFor(anyUrl())); }
    private void exactPost() {
        server.verify(1,postRequestedFor(anyUrl()));
        server.verify(1,postRequestedFor(urlEqualTo(labels?ISSUE+"/labels":COMMENTS))
                .withRequestBody(equalTo(labels?"{\"labels\":[\"bug\"]}":Json.encode(Map.of("body",body)))));
        assertThat(server.getAllServeEvents()).allMatch(e -> Set.of("GET","POST").contains(e.getRequest().getMethod().getName()));
    }
    private void failed(String code,String status) {
        assertThat(value("error_class")).isEqualTo(code);
        assertThat(value("status")).isEqualTo("DEAD_LETTER");
        assertThat(parent()).isEqualTo(status);
    }
    private String parent() { return db.queryForObject("SELECT approval_status FROM proposed_actions",String.class); }
    private String value(String column) {
        return db.queryForMap("SELECT * FROM action_executions WHERE id=?",id).get(column).toString();
    }
}
