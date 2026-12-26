package com.akshay.triageagent.approval;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.akshay.triageagent.agent.AgentFixtures;
import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.approval.ActionStore.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.LoopbackWriter;
import com.akshay.triageagent.queue.RateLimitedException;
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
    private final ApplicationContext api;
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
        this.api = api;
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
        labels = Set.of("title","body","closed","exclusive","labels","successThenStale","generation",
                "deniedLabel","deletedLabel","restart","reversion").contains(scenario);
        id = db.queryForObject("SELECT id FROM action_executions WHERE action_type=?",UUID.class,
                labels ? "APPLY_LABELS" : "POST_COMMENT");
        db.update("UPDATE action_executions SET next_run_at=clock_timestamp()-interval '1 hour' WHERE id=?",id);
        if (Set.of("malformed","oversize","incorrect","timeout","crash","checkExpiry","staleCheck",
                "emptyCheck","checkAccount","checkIntegrity","finalThrottle").contains(scenario)) {
            db.update("UPDATE action_executions SET attempt_count=3,lease_version=3 WHERE id=?",id);
        }
        if (scenario.equals("lateLanding")) {
            db.update("UPDATE action_executions SET attempt_count=2,lease_version=2 WHERE id=?",id);
        }
        lease = store.claim("dispatch");
        assertThat(lease.target().id()).isEqualTo(id);
        sibling = scenario.equals("restart") ? null : store.claim("sibling");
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
        executor = newExecutor(store,repo,settings);
    }

    private ActionExecutor newExecutor(ActionStore actions, RepositoryProperties repo, QueueProperties settings) {
        return new ActionExecutor(actions,LoopbackWriter.create(server.port(),repo),AgentFixtures.LIMITS,settings,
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
            case "comment503","restoredPermission" -> { recoverComment(); return; }
            case "reversion" -> { reversion(); return; }
            case "staleRace" -> { staleRace(); return; }
            case "deniedLabel","deletedLabel","restart" -> { labelThenComment(); return; }
            case "recordedTimeout","lateLanding" -> { remoteEffect(); return; }
            case "prior403","priorGuided","priorUnguided","priorExpiry","priorCutoff",
                    "timeout429","timeoutSecondary","malformedThrottle","finalThrottle","readThrottle",
                    "checkGenerations","badClass","badNote","overlap","conflictText","conflictAuthor","edited" -> {
                correctiveTransition();
                return;
            }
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

    private void correctiveTransition() throws Exception {
        store.finish(sibling,null,null,null,null);
        var completed = db.queryForMap("SELECT * FROM action_executions WHERE id<>?",id);
        switch (scenario) {
            case "timeout429","timeoutSecondary","malformedThrottle","finalThrottle" -> throttledSearch();
            case "prior403","priorGuided","priorUnguided","priorExpiry","priorCutoff" -> inheritedUncertainty();
            case "checkGenerations","readThrottle","badClass","badNote" -> checkOnly();
            default -> commentIdentity();
        }
        assertThat(db.queryForMap("SELECT * FROM action_executions WHERE id<>?",id)).isEqualTo(completed);
    }

    private void state(String status,String code,String note,int attempts,long version,String rollup) {
        var row = db.queryForMap("SELECT * FROM action_executions WHERE id=?",id);
        assertThat(row.get("status")).isEqualTo(status);
        assertThat(row.get("error_class")).isEqualTo(code);
        assertThat(row.get("last_error")).isEqualTo(note);
        assertThat(row.get("attempt_count")).isEqualTo(attempts);
        assertThat(row.get("lease_version")).isEqualTo(version);
        assertThat(parent()).isEqualTo(rollup);
    }

    private void delay(int seconds) {
        // Compare database timestamps, allowing for HTTP parsing and lock acquisition.
        double delta = db.queryForObject("""
                SELECT extract(epoch FROM next_run_at-updated_at) FROM action_executions WHERE id=?
                """,Double.class,id);
        assertThat(delta).isBetween(seconds-2.0,seconds+2.0);
        assertThat(store.claim("early")).isNull();
    }

    private Lease due() {
        db.update("UPDATE action_executions SET next_run_at=clock_timestamp() WHERE id=?",id);
        return store.claim("next");
    }

    private void throttledSearch() {
        boolean timeout = scenario.startsWith("timeout");
        boolean secondary = scenario.equals("timeoutSecondary");
        boolean exhausted = scenario.equals("finalThrottle");
        var refusal = secondary ? aResponse().withStatus(403)
                .withBody("{\"message\":\"You have exceeded a secondary rate limit\"}")
                : aResponse().withStatus(429).withHeader("Retry-After",scenario.equals("malformedThrottle")?"999999":"3600");
        server.stubFor(post(COMMENTS).inScenario("post").whenScenarioStateIs("Started").willSetStateTo("landed")
                .willReturn(timeout ? okJson(posted).withFixedDelay(4500) : okJson("{")));
        server.stubFor(get(HISTORY).inScenario("post").whenScenarioStateIs("landed").willReturn(refusal));
        execute(lease);
        exactPost();
        server.verify(2,getRequestedFor(urlEqualTo(HISTORY)));
        String original = timeout?"RETRYABLE":"MALFORMED";
        String note = (secondary?"RATE_LIMITED_1":"RATE_LIMITED")+":"+original+":POSSIBLE";
        state(exhausted?"DEAD_LETTER":"RETRY_WAIT",exhausted?"OUTCOME_UNKNOWN":original,note,
                exhausted?4:1,exhausted?4:1,exhausted?"EXECUTION_FAILED":"APPROVED");
        delay(secondary?60:scenario.equals("malformedThrottle")?86400:3600);
        if (exhausted) {
            assertThatThrownBy(() -> store.retry(id,4)).isInstanceOf(ResponseStatusException.class);
            store.reconcile(id,4);
            state("PENDING","RECONCILE","CHECK_ONLY",4,4,"APPROVED");
            delay(3600);
        }
        if (scenario.equals("malformedThrottle")) {
            var second = due();
            store.finish(second,"MALFORMED",null,null,null);
            state("DEAD_LETTER","OUTCOME_UNKNOWN","MALFORMED:POSSIBLE",2,2,"EXECUTION_FAILED");
        }
        exactPost();
    }

    private void inheritedUncertainty() {
        if (scenario.equals("prior403")) {
            server.stubFor(post(COMMENTS).willReturn(okJson("{")));
            execute(lease);
            exactPost();
            state("RETRY_WAIT","MALFORMED","MALFORMED:POSSIBLE",1,1,"APPROVED");
            server.resetRequests();
            server.stubFor(post(COMMENTS).willReturn(aResponse().withStatus(403)));
            execute(due());
            exactPost();
            state("DEAD_LETTER","OUTCOME_UNKNOWN","FATAL:MALFORMED:POSSIBLE",2,2,"EXECUTION_FAILED");
            assertThatThrownBy(() -> store.retry(id,2)).isInstanceOf(ResponseStatusException.class);
            return;
        }
        // Seed the ambiguous boundary through the real fenced store, without sending a POST.
        store.armPost(lease,store.load(lease));
        store.finish(lease,"RETRYABLE","POSSIBLE",null,null);
        state("RETRY_WAIT","RETRYABLE","RETRYABLE:POSSIBLE",1,1,"APPROVED");
        if (scenario.equals("priorExpiry")) {
            for (int attempt=2;attempt<=4;attempt++) {
                assertThat(due().possible()).isTrue();
                expire();
                store.recover();
                boolean terminal = attempt==4;
                state(terminal?"DEAD_LETTER":"RETRY_WAIT",terminal?"OUTCOME_UNKNOWN":"EXPIRED",
                        "EXPIRED:POSSIBLE",attempt,attempt,terminal?"EXECUTION_FAILED":"APPROVED");
            }
            assertThat(store.claim("exhausted")).isNull();
            assertThatThrownBy(() -> store.retry(id,4)).isInstanceOf(ResponseStatusException.class);
        } else if (scenario.equals("priorUnguided")) {
            long version=1;
            for (int minutes : List.of(1,2,4,8,16,16)) {
                var next = due();
                store.finish(next,"RATE_LIMITED",null,null,RateLimitedException.withoutGuidance(java.time.Instant.now()));
                state("RETRY_WAIT","RATE_LIMITED","RATE_LIMITED_"+minutes+":POSSIBLE",1,++version,"APPROVED");
                delay(minutes*60);
                assertThat(next.attempt()).isEqualTo(2);
            }
        } else {
            boolean cutoff = scenario.equals("priorCutoff");
            if (cutoff) db.update("UPDATE action_executions SET lease_version=11 WHERE id=?",id);
            server.stubFor(get("/user").willReturn(aResponse().withStatus(429).withHeader("Retry-After","1")));
            execute(due());
            state(cutoff?"DEAD_LETTER":"RETRY_WAIT",cutoff?"OUTCOME_UNKNOWN":"RATE_LIMITED",
                    "RATE_LIMITED:POSSIBLE",cutoff?2:1,cutoff?12:2,cutoff?"EXECUTION_FAILED":"APPROVED");
            delay(10);
            if (cutoff) assertThatThrownBy(() -> store.retry(id,12)).isInstanceOf(ResponseStatusException.class);
        }
        noPost();
    }

    private void checkOnly() throws Exception {
        store.armPost(lease,store.load(lease));
        store.finish(lease,"FATAL","POSSIBLE",null,null);
        state("DEAD_LETTER","OUTCOME_UNKNOWN","FATAL:POSSIBLE",1,1,"EXECUTION_FAILED");
        if (scenario.equals("checkGenerations")) {
            var barrier = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                Callable<UUID> request = () -> { barrier.await(5,TimeUnit.SECONDS); return store.reconcile(id,1); };
                var a = pool.submit(request);
                var b = pool.submit(request);
                assertThat(a.get(10,TimeUnit.SECONDS)).isEqualTo(b.get(10,TimeUnit.SECONDS));
            }
        } else store.reconcile(id,1);
        state("PENDING","RECONCILE","CHECK_ONLY",1,1,"APPROVED");
        if (scenario.startsWith("bad")) {
            boolean badClass = scenario.equals("badClass");
            db.update("UPDATE action_executions SET error_class=?,last_error=? WHERE id=?",
                    badClass?"EXPIRED":"RECONCILE",badClass?"CHECK_ONLY":"EXPIRED",id);
            store.recover();
            assertThat(store.claim("ordinary")).isNull();
            assertThatThrownBy(() -> store.retry(id,1)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> store.reconcile(id,1)).isInstanceOf(ResponseStatusException.class);
            state("PENDING",badClass?"EXPIRED":"RECONCILE",badClass?"CHECK_ONLY":"EXPIRED",1,1,"APPROVED");
            noPost();
            return;
        }
        boolean throttle = scenario.equals("readThrottle");
        if (throttle) server.stubFor(get(HISTORY).willReturn(aResponse().withStatus(429).withHeader("Retry-After","3600")));
        for (long version=2; version<=4; version++) {
            var check = store.claim("review");
            assertThat(check.readOnly()).isTrue();
            state("PROCESSING","RECONCILE","CHECK_ONLY",1,version,"APPROVED");
            assertThat(store.claim("duplicate")).isNull();
            execute(check);
            noPost();
            state("DEAD_LETTER","OUTCOME_UNKNOWN",throttle?"RATE_LIMITED:POSSIBLE":"RETRYABLE:POSSIBLE",
                    1,version,"EXECUTION_FAILED");
            long old = version-1;
            assertThatThrownBy(() -> store.reconcile(id,old)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> store.retry(id,check.version())).isInstanceOf(ResponseStatusException.class);
            assertThat(store.claim("no-loop")).isNull();
            if (throttle) {
                delay(3600);
                store.reconcile(id,version);
                delay(3600);
                break;
            }
            if (version<4) store.reconcile(id,version);
        }
        server.verify(throttle?1:3,getRequestedFor(urlEqualTo(HISTORY)));
        noPost();
    }

    private void commentIdentity() {
        String edited = posted.replace("Check","Edited");
        if (scenario.equals("edited")) server.stubFor(get(HISTORY).willReturn(okJson("["+edited+"]")));
        else {
            String second = switch (scenario) {
                case "overlap" -> posted;
                case "conflictText" -> edited;
                default -> posted.replace("\"id\":20","\"id\":21");
            };
            String path = COMMENTS+"?per_page=100&page=2";
            String link = "<http://127.0.0.1:"+server.port()+path+">; rel=\"next\"";
            server.stubFor(get(HISTORY).willReturn(okJson("["+posted+"]").withHeader("Link",link)));
            server.stubFor(get(path).willReturn(okJson("["+second+"]")));
        }
        execute(lease);
        noPost();
        if (!scenario.equals("edited")) server.verify(1,getRequestedFor(urlEqualTo(COMMENTS+"?per_page=100&page=2")));
        if (scenario.equals("conflictAuthor")) {
            state("RETRY_WAIT","MALFORMED","MALFORMED",1,1,"APPROVED");
            assertThat(db.queryForObject("SELECT external_ref FROM action_executions WHERE id=?",String.class,id)).isNull();
        } else {
            state("SUCCEEDED",null,scenario.equals("overlap")?null:"CONTENT_DIVERGED",1,1,"EXECUTED");
            assertThat(value("external_ref")).isEqualTo(REFERENCE);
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

    private void rejected(Lease target) {
        assertThatExceptionOfType(ResponseStatusException.class)
                .isThrownBy(() -> store.retry(target.target().id(),target.version()))
                .satisfies(e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    private void reversion() throws Exception {
        server.stubFor(get(ISSUE).willReturn(okJson(SNAPSHOT.replace("A title","Changed"))));
        execute(lease);
        execute(sibling);
        failed("STALE","STALE");
        var frozen = db.queryForList("SELECT * FROM action_executions ORDER BY id");
        assertThat(frozen).hasSize(2).allSatisfy(row -> assertThat(row)
                .containsEntry("status","DEAD_LETTER").containsEntry("error_class","STALE"));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CyclicBarrier(2);
            Callable<Void> retry = () -> { start.await(5,TimeUnit.SECONDS); rejected(lease); return null; };
            var first = pool.submit(retry);
            var second = pool.submit(retry);
            first.get(10,TimeUnit.SECONDS);
            second.get(10,TimeUnit.SECONDS);
        }
        server.stubFor(get(ISSUE).willReturn(okJson(SNAPSHOT)));
        var writer = LoopbackWriter.create(server.port(),new RepositoryProperties("fixture","test"));
        assertThat(writer.issue(1).title()).isEqualTo("A title");
        rejected(lease);
        rejected(sibling);
        assertThat(store.claim("reverted")).isNull();
        assertThat(db.queryForList("SELECT * FROM action_executions ORDER BY id")).isEqualTo(frozen);
        failed("STALE","STALE");
        noPost();
    }

    public static void verifyFreshApproval(ApplicationContext api, JdbcTemplate db) {
        var review = api.getBean(ReviewStore.class);
        var fresh = db.queryForObject("SELECT id FROM proposed_actions WHERE approval_status='PENDING_APPROVAL'",UUID.class);
        var old = db.queryForObject("SELECT id FROM proposed_actions WHERE approval_status='STALE'",UUID.class);
        var history = db.queryForList("SELECT * FROM action_executions ORDER BY id");
        assertThat(history).hasSize(2);
        review.approve(review.read("fixture/test",fresh,false),new Reviewers.Reviewer(42,"user"),AgentFixtures.open(),
                new Confirmations.Selection(List.of("bug"),"Check"),null);
        assertThat(db.queryForList("SELECT * FROM action_executions WHERE proposal_id=? ORDER BY id",old))
                .isEqualTo(history);
        assertThat(db.queryForList("""
                SELECT n.action_type FROM action_executions n JOIN action_executions o USING(action_type)
                WHERE n.proposal_id=? AND o.proposal_id=? AND n.id<>o.id AND n.execution_key<>o.execution_key
                AND n.status='PENDING' AND n.attempt_count=0 AND n.lease_version=0
                AND n.payload_json->>'approvedContentHash'=o.payload_json->>'approvedContentHash'
                """,String.class,fresh,old)).containsExactlyInAnyOrder("APPLY_LABELS","POST_COMMENT");
    }

    private void staleRace() throws Exception {
        // Hold the production issue lock through the outer commit. Both competing
        // transactions must already be waiting when the stale outcome becomes visible.
        var tx = new org.springframework.transaction.support.TransactionTemplate(api.getBean(PlatformTransactionManager.class));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var contenders = new ArrayList<Future<?>>();
            tx.executeWithoutResult(s -> {
                store.finish(lease,"STALE",null,null,null);
                contenders.add(pool.submit(() -> store.finish(sibling,"FATAL",null,null,null)));
                contenders.add(pool.submit(() -> rejected(lease)));
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while (db.queryForObject("""
                        SELECT count(*) FROM pg_locks w JOIN pg_locks h USING(locktype,database,classid,objid,objsubid)
                        WHERE h.pid=pg_backend_pid() AND h.locktype='advisory' AND h.granted AND NOT w.granted
                        """,Integer.class)<2) {
                    if (System.nanoTime()>deadline) fail("both operations must contend on the issue lock");
                }
            });
            for (var f : contenders) f.get(10,TimeUnit.SECONDS);
        }
        failed("STALE","STALE");
        assertThat(db.queryForMap("SELECT status,error_class FROM action_executions WHERE id=?",sibling.target().id()))
                .containsEntry("status","DEAD_LETTER").containsEntry("error_class","FATAL");
        rejected(sibling);
        assertThat(store.claim("retry")).isNull();
        noPost();
    }

    private void recoverComment() {
        store.finish(sibling,null,null,null,null);
        var label = db.queryForMap("SELECT * FROM action_executions WHERE action_type='APPLY_LABELS'");
        assertThat(label).containsEntry("status","SUCCEEDED");
        boolean ambiguous = scenario.equals("comment503");
        server.stubFor(post(COMMENTS).willReturn(aResponse().withStatus(ambiguous ? 503 : 403)));
        execute(lease);
        exactPost();
        server.resetRequests();
        if (ambiguous) {
            state("RETRY_WAIT","RETRYABLE","RETRYABLE:POSSIBLE",1,1,"APPROVED");
            delay(10);
            // The remote effect becomes visible only after the initial reconciliation.
            server.stubFor(get(HISTORY).willReturn(okJson("["+posted+"]")));
            execute(due());
            noPost();
        } else {
            failed("FATAL","EXECUTION_FAILED");
            assertThat(store.claim("automatic")).isNull();
            server.stubFor(post(COMMENTS).willReturn(okJson(posted)));
            store.retry(id,lease.version());
            execute(store.claim("manual"));
            exactPost();
        }
        assertThat(value("status")).isEqualTo("SUCCEEDED");
        assertThat(value("external_ref")).isEqualTo(REFERENCE);
        assertThat(parent()).isEqualTo("EXECUTED");
        assertThat(db.queryForMap("SELECT * FROM action_executions WHERE action_type='APPLY_LABELS'"))
                .isEqualTo(label);
    }

    private void labelThenComment() {
        boolean deleted = scenario.equals("deletedLabel");
        boolean denied = scenario.equals("deniedLabel");
        if (deleted) server.stubFor(get(LABELS).willReturn(okJson("[]")));
        if (denied) server.stubFor(post(ISSUE+"/labels").willReturn(aResponse().withStatus(403)));
        execute(lease);
        if (deleted) {
            noPost();
            assertThat(value("last_error")).isEqualTo("NO_OP_DROPPED_1");
        } else exactPost();
        if (denied) failed("FATAL","EXECUTION_FAILED");
        else {
            assertThat(value("status")).isEqualTo("SUCCEEDED");
            assertThat(parent()).isEqualTo("APPROVED");
        }
        var completed = db.queryForMap("SELECT * FROM action_executions WHERE id=?",id);
        var comment = db.queryForMap("SELECT * FROM action_executions WHERE action_type='POST_COMMENT'");
        if (scenario.equals("restart")) {
            assertThat(comment).containsEntry("status","PENDING").containsEntry("attempt_count",0)
                    .containsEntry("lease_version",0L);
            executor.close();
            var repo = new RepositoryProperties("fixture","test");
            var settings = api.getBean(QueueProperties.class);
            var replacement = new ActionStore(db,api.getBean(PlatformTransactionManager.class),repo,settings);
            try (var next = newExecutor(replacement,repo,settings)) {
                replacement.recover();
                var pending = replacement.claim("replacement");
                assertThat(pending.target().id()).isEqualTo(comment.get("id"));
                next.execute(pending,new AtomicBoolean());
                assertThat(replacement.claim("again")).isNull();
            }
        } else execute(sibling);
        assertThat(db.queryForMap("SELECT * FROM action_executions WHERE id=?",id)).isEqualTo(completed);
        assertThat(db.queryForMap("SELECT * FROM action_executions WHERE id=?",comment.get("id")))
                .containsEntry("execution_key",comment.get("execution_key")).containsEntry("external_ref",REFERENCE)
                .containsEntry("status","SUCCEEDED").containsEntry("attempt_count",1).containsEntry("lease_version",1L);
        assertThat(parent()).isEqualTo(denied?"EXECUTION_FAILED":"EXECUTED");
        server.verify(deleted?1:2,postRequestedFor(anyUrl()));
        server.verify(1,postRequestedFor(urlEqualTo(COMMENTS)).withRequestBody(equalTo(Json.encode(Map.of("body",body)))));
    }

    private void remoteEffect() throws Exception {
        store.finish(sibling,null,null,null,null);
        boolean late = scenario.equals("lateLanding");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var landed = new CountDownLatch(1);
        var effects = new CopyOnWriteArrayList<String>();
        // Keep the HTTP response outstanding beyond the client's real deadline.
        // Recording the write and publishing it to history are separate events.
        afterPost = () -> {
            if (!late) effects.add(posted);
            entered.countDown();
            try {
                if (!release.await(45,TimeUnit.SECONDS)) throw new AssertionError("POST never released");
                if (late) effects.add(posted);
                landed.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var original = pool.submit(() -> execute(lease));
            try {
                assertThat(entered.await(15,TimeUnit.SECONDS)).isTrue();
                assertThat(value("error_class")).isEqualTo("DISPATCHING");
                if (late) {
                    expire();
                    store.recover();
                    assertThat(value("last_error")).isEqualTo("EXPIRED:POSSIBLE");
                    var next = store.claim("replacement");
                    assertThat(next.attempt()).isEqualTo(4);
                    assertThat(next.possible()).isTrue();
                    // An incomplete listing cannot authorize dispatch. A complete
                    // but lagging empty listing would still carry duplicate risk.
                    server.stubFor(get(HISTORY).willReturn(okJson("[]").withHeader("Link","invalid")));
                    execute(next);
                    failed("OUTCOME_UNKNOWN","EXECUTION_FAILED");
                    rejected(next);
                    assertThat(effects).isEmpty();
                    assertThat(store.claim("blind")).isNull();
                } else {
                    original.get(20,TimeUnit.SECONDS);
                    assertThat(effects).containsExactly(posted);
                    assertThat(value("status")).isEqualTo("RETRY_WAIT");
                    assertThat(value("last_error")).isEqualTo("RETRYABLE:POSSIBLE");
                    assertThat(parent()).isEqualTo("APPROVED");
                }
                server.verify(2,getRequestedFor(urlEqualTo(HISTORY)));
            } finally { release.countDown(); }
            assertThat(landed.await(10,TimeUnit.SECONDS)).isTrue();
            original.get(20,TimeUnit.SECONDS);
        }
        assertThat(effects).containsExactly(posted);
        server.stubFor(get(HISTORY).willReturn(okJson("["+effects.getFirst()+"]")));
        if (late) {
            failed("OUTCOME_UNKNOWN","EXECUTION_FAILED");
            store.reconcile(id,4);
        } else db.update("UPDATE action_executions SET next_run_at=clock_timestamp() WHERE id=?",id);
        var check = store.claim("visible");
        assertThat(check.readOnly()).isEqualTo(late);
        execute(check);
        assertThat(value("status")).isEqualTo("SUCCEEDED");
        assertThat(value("external_ref")).isEqualTo(REFERENCE);
        assertThat(value("attempt_count")).isEqualTo(late?"4":"2");
        assertThat(value("lease_version")).isEqualTo(late?"5":"2");
        assertThat(parent()).isEqualTo("EXECUTED");
        server.verify(3,getRequestedFor(urlEqualTo(HISTORY)));
        exactPost();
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
    private void noPost() {
        server.verify(0,postRequestedFor(anyUrl()));
        assertThat(server.getAllServeEvents()).allMatch(e -> "GET".equals(e.getRequest().getMethod().getName()));
    }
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
