package com.akshay.triageagent.approval;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.approval.ReviewStore.Proposal;
import com.akshay.triageagent.config.RuntimeRoleIsolationTests;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.queue.RetryableException;
import com.akshay.triageagent.queue.RateLimitedException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApprovalWebTests {
    private final ActionStore actions = mock(ActionStore.class);
    private final ReviewStore store = mock(ReviewStore.class);
    private final GithubReader reader = mock(GithubReader.class);
    private final UUID id = UUID.randomUUID();
    private final String url = "/approvals/" + id;
    private final String repo = "sample-org/sandbox";
    private ConfigurableApplicationContext context;
    private MockMvc mvc;
    private Proposal proposal;

    private Issue issue(String title) {
        return new Issue(7, 1, title, "details", "open", Instant.EPOCH, new Author(1, "user", "User"),
                "NONE", List.of(), "https://github.com/" + repo + "/issues/1");
    }

    @BeforeAll void start() {
        when(reader.repository()).thenReturn(repo);
        var app = RuntimeRoleIsolationTests.application(Map.of("TRIAGE_RUNTIME_ROLE", "api"));
        app.addInitializers(c -> {
            var ctx = (GenericApplicationContext) c;
            ctx.registerBean("testActions", ActionStore.class, () -> actions, b -> b.setPrimary(true));
            ctx.registerBean("testReader", GithubReader.class, () -> reader, b -> b.setPrimary(true));
            ctx.registerBean("testStore", ReviewStore.class, () -> store, b -> b.setPrimary(true));
        });
        context = app.run("--triage.agent.exclusive-label-groups[0]=bug,feature");
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
    }

    @Test void retryRequiresReviewerAndCsrf() throws Exception {
        String path = "/executions/"+id+"/retry";
        mvc.perform(post(path).with(user(42))).andExpect(status().isForbidden());
        mvc.perform(post(path).with(user(42)).with(csrf().useInvalidToken())).andExpect(status().isForbidden());
        mvc.perform(post(path).with(user(99)).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(actions);
        when(actions.retry(id,4L)).thenReturn(id);
        mvc.perform(post(path).with(user(42)).with(csrf()).param("lease_version","4")).andExpect(redirectedUrl(url+"/executions"));
        verify(actions).retry(id,4L);
    }

    @ParameterizedTest @ValueSource(strings={"retry","reconcile"})
    void generationRequired(String operation) throws Exception {
        String path = "/executions/"+id+"/"+operation;
        for (String invalid : List.of("", "-1","01"," 2","1.0","+1","9223372036854775808")) {
            mvc.perform(post(path).with(user(42)).with(csrf()).param("lease_version",invalid))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(path).with(user(42)).with(csrf())).andExpect(status().isBadRequest());
        mvc.perform(post(path).with(user(42)).with(csrf()).param("lease_version","1","1"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).with(user(99)).with(csrf()).param("lease_version","1")).andExpect(status().isForbidden());
        mvc.perform(post(path).with(user(42)).param("lease_version","1")).andExpect(status().isForbidden());
        verifyNoInteractions(actions);
    }

    @Test void recoveryFormOnlyOffersReadOnlyCheck() throws Exception {
        when(store.executions(id)).thenReturn(List.of(Map.of("id",id,"action_type","POST_COMMENT",
                "status","DEAD_LETTER","attempt_count",4,"updated_at","today","last_error","raw-secret",
                "lease_version",7L,"error_class","OUTCOME_UNKNOWN")));
        var html = mvc.perform(get(url+"/executions").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("OUTCOME_UNKNOWN","may already exist","lease_version","/reconcile","_csrf")
                .doesNotContain("raw-secret","/retry");
        when(actions.reconcile(id,7L)).thenReturn(id);
        mvc.perform(post("/executions/"+id+"/reconcile").with(user(42)).with(csrf()).param("lease_version","7"))
                .andExpect(redirectedUrl(url+"/executions"));
        verify(actions).reconcile(id,7L);
    }

    @ParameterizedTest @ValueSource(strings={"ISSUE_UNAVAILABLE","CONTENT_DIVERGED","DUPLICATE_EFFECT"})
    void safeOutcomeDiagnostics(String code) throws Exception {
        boolean failed = code.equals("ISSUE_UNAVAILABLE");
        when(store.executions(id)).thenReturn(List.of(Map.of("id",id,"action_type","POST_COMMENT",
                "status",failed?"DEAD_LETTER":"SUCCEEDED","attempt_count",1,"updated_at","today",
                "last_error",code,"error_class",failed?code:"","lease_version",1L)));
        var html = mvc.perform(get(url+"/executions").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains(failed?"could not return":code.equals("CONTENT_DIVERGED")?"differs":"Multiple");
    }

    @ParameterizedTest
    @ValueSource(strings={"dispatch","retry","processing","throttled","unknown","resolved","labels"})
    void intermediateEffectWarnings(String scenario) throws Exception {
        String status = switch (scenario) {
            case "retry","throttled" -> "RETRY_WAIT";
            case "unknown" -> "DEAD_LETTER";
            case "resolved" -> "SUCCEEDED";
            default -> "PROCESSING";
        };
        String code = switch (scenario) {
            case "dispatch" -> "DISPATCHING";
            case "unknown" -> "OUTCOME_UNKNOWN";
            case "processing" -> "EXPIRED";
            case "resolved" -> "";
            default -> "MALFORMED";
        };
        String note = switch (scenario) {
            case "dispatch" -> "raw-provider";
            case "throttled" -> "RATE_LIMITED_1:MALFORMED:POSSIBLE";
            default -> "raw-provider:POSSIBLE";
        };
        when(store.executions(id)).thenReturn(List.of(Map.of("id",id,"action_type",
                scenario.equals("labels")?"APPLY_LABELS":"POST_COMMENT","status",status,"attempt_count",2,
                "updated_at","today","last_error",note,"error_class",code,"lease_version",2L,"next_run_at","tomorrow")));
        var html = mvc.perform(get(url+"/executions").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).doesNotContain("raw-provider","RATE_LIMITED_1",":POSSIBLE");
        if (Set.of("resolved","labels").contains(scenario)) assertThat(html).doesNotContain("may already exist");
        else assertThat(html).contains("may already exist");
        if (scenario.equals("throttled")) assertThat(html).contains("Manual requests also respect","tomorrow");
    }

    @Test void executionDiagnosticsAreAllowListed() throws Exception {
        when(store.executions(id)).thenReturn(List.of(Map.of("id",id,"action_type","POST_COMMENT",
                "status","SUCCEEDED","attempt_count",1,"updated_at","today","last_error","raw-secret",
                "external_ref","https://attacker.invalid/")));
        var html = mvc.perform(get(url+"/executions").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Charged attempts").doesNotContain("raw-secret","attacker.invalid");
    }

    @AfterAll void close() { if (context != null) context.close(); }

    @BeforeEach void setup() {
        reset(store, reader, actions);
        when(reader.repository()).thenReturn(repo);
        when(reader.freshLabels()).thenReturn(List.of(new Label(1,"bug","",""), new Label(2,"feature","","")));
        when(reader.getIssue(1)).thenReturn(issue("Title"));
        var fields = new HashMap<String,Object>();
        for (var key : List.of("triage_summary","rationale","duplicate_issue_number","confidence","needs_human_triage",
                "validation_notes","model_name","latency_ms","estimated_cost_usd")) fields.put(key,null);
        fields.put("issue_title", "<script>alert(1)</script>");
        fields.put("issue_body", "ghp_synthetic fixture-secret");
        proposal = new Proposal(id, UUID.randomUUID(), repo, 1, "7", 1, "PENDING_APPROVAL",
                SnapshotHash.review(issue("Title")), null, "[]", List.of("bug"), "Safe", fields);
        when(store.read(repo, id, false)).thenReturn(proposal);
        when(store.tools(proposal.run())).thenReturn(List.of(new HashMap<>(Map.of("tool_name", "<img>", "step_index",1,
                "success",true,"duration_ms",2,"result_bytes",5))));
        when(store.counts(repo)).thenReturn(Map.of("pending", 21, "human", 1, "stale", 0));
        when(store.page(repo, 0)).thenReturn(List.of(new HashMap<>(Map.of("id", id, "issue_title", "Title",
                "issue_number",1,"created_at","today","needs_human_triage",true))));
    }

    private RequestPostProcessor user(long id) {
        var client = context.getBean(ClientRegistrationRepository.class).findByRegistrationId("github");
        return oauth2Login().clientRegistration(client).attributes(a -> {
            a.put("id", id);
            a.put("login", "reviewer");
        }).authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_REVIEWER"));
    }

    @Test void security() throws Exception {
        mvc.perform(get("/approvals")).andExpect(redirectedUrl("/oauth2/authorization/github"));
        mvc.perform(get("/oauth2/authorization/github").header("X-Forwarded-Host","attacker.invalid"))
                .andExpect(status().is3xxRedirection()).andExpect(result ->
                        assertThat(result.getResponse().getRedirectedUrl()).contains("review.example.org","read:user")
                                .doesNotContain("attacker.invalid","repo:"));
        mvc.perform(get("/review-denied")).andExpect(status().isForbidden()).andExpect(content()
                .string(org.hamcrest.Matchers.containsString("Sign in")));
        mvc.perform(get("/approvals").with(user(43))).andExpect(status().isForbidden());
        mvc.perform(post(url + "/approve").with(user(42))).andExpect(status().isForbidden());
        mvc.perform(post(url + "/reject").with(user(42)).with(csrf().useInvalidToken())).andExpect(status().isForbidden());
        mvc.perform(post("/logout").with(user(42))).andExpect(status().isForbidden());
        mvc.perform(post("/logout").with(user(42)).with(csrf())).andExpect(redirectedUrl("/review-denied"));
        verifyNoInteractions(store);
        var env = context.getEnvironment();
        assertThat(env.getProperty("server.servlet.session.cookie.secure")).isEqualTo("true");
        assertThat(env.getProperty("server.servlet.session.cookie.http-only")).isEqualTo("true");
        assertThat(env.getProperty("server.servlet.session.cookie.same-site")).isEqualTo("lax");
        assertThat(env.getProperty("server.servlet.session.timeout")).isEqualTo("30m");
    }

    @Test void pages() throws Exception {
        mvc.perform(get("/approvals").with(user(42))).andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("frame-ancestors 'none'")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Next")));
        mvc.perform(get("/approvals?page=10001").with(user(42))).andExpect(status().isBadRequest());
        String html = mvc.perform(get(url).with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("&lt;script&gt;", "&lt;img&gt;", "_csrf", url + "/approve", url + "/save")
                .doesNotContain("<script>", "<img>", "fixture-secret", "ghp_synthetic");
        mvc.perform(get(url + "/executions").with(user(42))).andExpect(status().isOk());
        mvc.perform(post(url + "/executions").with(user(42)).with(csrf())).andExpect(status().isMethodNotAllowed());
    }

    @ParameterizedTest
    @ValueSource(strings={"overview","activity","getting-started","evaluations","ui/review.js"})
    void workspaceRoutes(String path) throws Exception {
        String route = "/approvals/" + path;
        when(store.counts(repo)).thenReturn(Map.of("pending",0,"total",0,"executed",0,"failed",0));
        mvc.perform(get(route)).andExpect(status().is3xxRedirection());
        mvc.perform(get(route).with(oauth2Login())).andExpect(status().isForbidden());
        // Static code is role protected. Data routes also recheck the numeric identity.
        if (!path.endsWith(".js")) {
            mvc.perform(get(route).with(user(99))).andExpect(status().isForbidden());
        }
        var response = mvc.perform(get(route).with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        if (path.endsWith(".js")) assertThat(response).contains("beforeunload");
        else assertThat(response).contains("aria-current=\"page\"","/approvals/getting-started",
                "/approvals/overview","/approvals/evaluations","/approvals/activity",repo,"reviewer","_csrf");
    }

    @Test void queueFilters() throws Exception {
        var row = new HashMap<>(store.page(repo,0).getFirst());
        row.put("approval_status","EXECUTED");
        row.put("issue_title","<script>ghp_synthetic</script>");
        when(store.proposals(repo,1,"EXECUTED","bug",21)).thenReturn(Collections.nCopies(21,row));
        var html = mvc.perform(get("/approvals?page=1&status=EXECUTED&q=bug").with(user(42)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Previous","Next","page=2&amp;status=EXECUTED&amp;q=bug","&lt;script&gt;")
                .doesNotContain("ghp_synthetic","<script>");
        assertThat(html.split("class=\"subject\"", -1)).hasSize(21);
        for (String filter : List.of("status=bogus","q="+"x".repeat(97),"page=-1")) {
            mvc.perform(get("/approvals?"+filter).with(user(42))).andExpect(status().isBadRequest());
        }
        mvc.perform(get("/approvals/activity?page=10001").with(user(42))).andExpect(status().isBadRequest());
    }

    @Test void emptyQueues() throws Exception {
        when(store.page(repo,0)).thenReturn(List.of());
        when(store.counts(repo)).thenReturn(Map.of("total",0,"pending",0));
        mvc.perform(get("/approvals").with(user(42))).andExpect(content().string(
                org.hamcrest.Matchers.containsString("No proposals yet")));
        when(store.counts(repo)).thenReturn(Map.of("total",2,"pending",0));
        mvc.perform(get("/approvals").with(user(42))).andExpect(content().string(
                org.hamcrest.Matchers.containsString("No pending proposals")));
        mvc.perform(get("/approvals?q=missing").with(user(42))).andExpect(content().string(
                org.hamcrest.Matchers.containsString("No matching proposals")));
    }

    @Test void approvedEvidenceIsReadOnly() throws Exception {
        when(store.read(repo,id,false)).thenReturn(new Proposal(id, proposal.run(), repo, 1, "7", 2, "APPROVED",
                proposal.snapshot(), null, """
                [{"type":"ISSUE","ref":"12"},{"type":"CODE","ref":"<img>","lineStart":2,"lineEnd":4}]
                """, List.of("bug"), "Checked", proposal.details()));
        var html = mvc.perform(get(url).with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Approved actions","Checked","Issue #12","&lt;img&gt;","lines 2")
                .doesNotContain("<img>",url+"/approve",url+"/reject",url+"/save");
    }

    @Test void queueNavigationPreservesSearchAndStatus() throws Exception {
        String html = mvc.perform(get("/approvals").param("status","EXECUTION_FAILED")
                .param("q","cache").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("https://github.com/"+repo,"nav-count","Clear filters",
                "name=\"status\" value=\"EXECUTION_FAILED\"","aria-current=\"page\">Failed</a>");
        for (String state : List.of("ALL","PENDING_APPROVAL","APPROVED","REJECTED","STALE",
                "SUPERSEDED","EXECUTED","EXECUTION_FAILED")) {
            assertThat(html).contains("status="+state+"&amp;q=cache");
        }
        verify(store,times(1)).counts(repo);
    }

    @Test void timelineGroupsUtcDaysAndEscapesEvents() throws Exception {
        var events = new ArrayList<Map<String,Object>>();
        for (String stamp : List.of("Jan 02, 2026 · 10:40","Jan 02, 2026 · 09:00","Jan 01, 2026 · 23:00")) {
            events.add(new HashMap<>(Map.of("happened",stamp,"kind","POST_COMMENT","state","DEAD_LETTER",
                    "issue_number",1,"issue_title","<script>unsafe</script>","id",id)));
        }
        when(store.activity(repo,0,21)).thenReturn(events);
        String html = mvc.perform(get("/approvals/activity").with(user(42))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html).containsOnlyOnce("Jan 02, 2026 · UTC").containsOnlyOnce("Jan 01, 2026 · UTC")
                .contains("10:40","Needs attention","Public comment","&lt;script&gt;",url)
                .doesNotContain("<script>unsafe");
        verify(store,never()).counts(repo);
    }

    @Test void reviewerGuidance() throws Exception {
        String guide = mvc.perform(get("/approvals/getting-started").with(user(42)))
                .andReturn().getResponse().getContentAsString();
        assertThat(guide).contains("Start reviewing issues","<summary>What happens when I save edits?");
        String review = mvc.perform(get(url).with(user(42))).andReturn().getResponse().getContentAsString();
        assertThat(review).contains("href=\"#review\"","id=\"review\"","id=\"selected-labels\"",
                "id=\"selected-comment\"","Saving edits does not publish","name=\"revision\"");
    }

    @Test void staleReview() throws Exception {
        var current = issue("Updated");
        when(reader.getIssue(1)).thenReturn(current);
        var html = mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","Safe")).andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Updated","Confirm changed issue");
        var match = Pattern.compile("name=\"ticket\" value=\"([0-9a-f-]+)\"").matcher(html);
        assertThat(match.find()).isTrue();
        verify(store, never()).approve(any(), any(), any(), any(), any());
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","Safe").param("ticket", match.group(1))).andExpect(redirectedUrl(url + "/executions"));
        verify(reader, times(2)).getIssue(1);
        verify(store).approve(eq(proposal), eq(new Reviewers.Reviewer(42,"reviewer")), eq(current),
                eq(new Confirmations.Selection(List.of(),"Safe")), eq(UUID.fromString(match.group(1))));
    }

    @ParameterizedTest
    @ValueSource(strings={"@other", "https://example.org", "![a](x)", "<b>bad</b>", "ＡＢＣ", "a\u0001b", "[link](url)"})
    void safetyPreview(String raw) throws Exception {
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1").param("comment",raw))
                .andExpect(status().isConflict()).andExpect(content().string(org.hamcrest.Matchers.containsString("sanitized draft")));
        verify(store, never()).approve(any(), any(), any(), any(), any());
    }

    @Test void invalidActionsAndSpoofing() throws Exception {
        for (String[] labels : List.of(new String[]{"bug","feature"}, new String[]{"bug","bug"}, new String[]{"unknown"})) {
            mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                    .param("comment","").param("labels", labels)).andExpect(status().isBadRequest());
        }
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","")).andExpect(status().isBadRequest());
        mvc.perform(post(url + "/reject").with(user(42)).with(csrf()).param("revision","1")
                .param("reason","Check").param("reviewer","evil")).andExpect(status().isBadRequest());
        mvc.perform(post(url + "/reject").with(user(42)).with(csrf()).param("revision","2")
                .param("reason","Check")).andExpect(status().isConflict());
        mvc.perform(post(url + "/reject").with(user(42)).with(csrf()).param("revision","1")
                .param("reason","Check").header("X-Reviewer","evil")).andExpect(redirectedUrl("/approvals"));
        verify(store).reject(proposal, new Reviewers.Reviewer(42,"reviewer"), "Check");
    }

    @Test void explicitResubmissionAndSave() throws Exception {
        var result = mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","@other")).andExpect(status().isConflict()).andReturn();
        assertThat(result.getResponse().getContentAsString()).contains(">at other</textarea>");
        verify(store, never()).approve(any(), any(), any(), any(), any());
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","at other")).andExpect(redirectedUrl(url + "/executions"));
        verify(store).approve(proposal, new Reviewers.Reviewer(42,"reviewer"),issue("Title"),
                new Confirmations.Selection(List.of(),"at other"),null);
        mvc.perform(post(url + "/save").with(user(42)).with(csrf()).param("revision","1")
                .param("labels","bug").param("comment","")).andExpect(redirectedUrl(url));
        verify(store).save(proposal,new Confirmations.Selection(List.of("bug"),""));
        verify(reader,times(3)).freshLabels();
    }

    @Test void malformedAndIneligible() throws Exception {
        for (String reason : List.of(" ", "x".repeat(501), "Bearer synthetic")) {
            mvc.perform(post(url + "/reject").with(user(42)).with(csrf()).param("revision","1")
                    .param("reason",reason)).andExpect(status().isBadRequest());
        }
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","First","Other")).andExpect(status().isBadRequest());
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","Check").param("confirmStale","true")).andExpect(status().isBadRequest());
        var base = issue("Title");
        when(reader.getIssue(1)).thenReturn(new Issue(7,1,"Title","details","open",Instant.EPOCH,
                base.author(),"NONE",List.of(new Label(2,"feature","","")),base.url()));
        mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                .param("comment","Check").param("labels","bug")).andExpect(status().isBadRequest());
        verify(store, never()).approve(any(), any(), any(), any(), any());
        verify(store, never()).reject(any(), any(), any());
    }

    @Test void unavailableAndClosed() throws Exception {
        var closed = new Issue(7,1,"Title","details","closed",Instant.EPOCH,null,"NONE",List.of(),issue("Title").url());
        when(reader.getIssue(1)).thenThrow(new RetryableException())
                .thenThrow(new RateLimitedException(Instant.EPOCH)).thenReturn(closed);
        for (int status : List.of(503,503,409)) {
            mvc.perform(post(url + "/approve").with(user(42)).with(csrf()).param("revision","1")
                    .param("comment","Safe")).andExpect(status().is(status));
        }
        verify(store, never()).approve(any(), any(), any(), any(), any());
    }
}
