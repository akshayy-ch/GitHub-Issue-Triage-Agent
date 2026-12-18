package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.*;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.queue.*;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.google.genai.metadata.GoogleGenAiUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;

import static com.akshay.triageagent.agent.AgentFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentTests {
    private final GithubReader github = mock(GithubReader.class);
    private final RunJournal journal = mock(RunJournal.class);
    private final JobContext job = job();
    private final Author person = new Author(1,"human","User");

    private RunContext run(AgentProperties limits) {
        return new RunContext(UUID.randomUUID(), job, limits, PRICE, journal);
    }

    private ValidatedResult validate(String raw,Set<String> labels,Set<Integer> hits,Set<String> urls,Redactor redact) {
        RunContext ctx=run(LIMITS);
        ctx.evidence.addAll(hits);
        ctx.issueUrls.addAll(urls);
        return new OutputValidator(ctx,"org/project",redact).validate(TriageResult.parse(raw),labels,List.of());
    }

    @Test void redactionAcrossBoundaries() {
        String secret = "AQ.synthetic_12-3";
        assertThat(REDACT.clean("(" + secret + "),\nfixture-private! Bearer demo; AIzademo"))
                .isEqualTo("([redacted]),\n[redacted]! [redacted]; [redacted]");
        assertThat(REDACT.clean("AQxplain")).isEqualTo("AQxplain");
        var data = issue(secret, secret, "open", person, "NONE");
        assertThat(Prompts.build(data,List.of(),REDACT,LIMITS,PRICE).user()).doesNotContain(secret);
        assertThat(validate(RESULT.replace("Evidence",secret),Set.of("bug"),Set.of(),Set.of(),REDACT)
                .rationale()).isEqualTo("REDACTED");
        when(github.searchIssues(anyString(),anyBoolean())).thenReturn(new Search(List.of(
                new Hit(2,2,secret,"open","url",secret,Instant.EPOCH)),false));
        var call = request(SimilarIssues.NAME,ARGS.replace("synthetic",secret)).getToolCalls().getFirst();
        assertThat(new SimilarIssues(github,REDACT).dispatch(run(LIMITS),call)).doesNotContain(secret);
        verify(github).searchIssues(argThat(s -> !s.contains("synthetic")),eq(false));
        verify(journal).tool(argThat(x -> !x.arguments().contains("synthetic") && !x.result().contains(secret)));
    }

    @Test void visibleLabelsRoundTrip() {
        var labels = List.of("a&b","quote\"","priority<high>","z>","AQ.synthetic","fixture-private",
                "\u03bb","a&b","x".repeat(51)).stream().map(name -> new Label(1,name,"abc",null)).toList();
        var prompt = Prompts.build(open(),labels,REDACT,LIMITS,PRICE);
        var visible = List.of("a&b","quote\"","\u03bb");
        assertThat(prompt.user()).contains(Json.encode(visible)).doesNotContain("priority","AQ.synthetic","fixture-private");
        assertThat(prompt.allowed()).containsExactlyInAnyOrderElementsOf(visible);
        assertThat(validate(RESULT.replace("[\"bug\"]",Json.encode(visible)),prompt.allowed(),
                Set.of(),Set.of(),REDACT).labels()).isEqualTo(visible);
    }

    @Test void replayConfiguration() {
        var original = prompts().replayHash();
        for (var setting : List.of(limits(5,10,Duration.ofSeconds(60),30000,16384),
                limits(6,9,Duration.ofSeconds(60),30000,16384),limits(6,10,Duration.ofSeconds(59),30000,16384),
                limits(6,10,Duration.ofSeconds(60),29999,16384),limits(6,10,Duration.ofSeconds(60),30000,4095))) {
            assertThat(Prompts.build(open(),List.of(LABEL),REDACT,setting,PRICE).replayHash()).isNotEqualTo(original);
        }
        for (Pricing policy : List.of(new Pricing("v2",PRICE.model(),PRICE.categories(),BigDecimal.ONE,true),
                new Pricing(PRICE.version(),PRICE.model(),PRICE.categories(),BigDecimal.TEN,true))) {
            assertThat(Prompts.build(open(),List.of(LABEL),REDACT,LIMITS,policy).replayHash()).isNotEqualTo(original);
        }
    }

    @Test void proseRequiresReturnedRepository() {
        String url = "https://github.com/org/project/issues/2";
        for (String ref : List.of("#2","ORG/project#2",url)) {
            validate(RESULT.replace("Evidence",ref),Set.of("bug"),Set.of(2),Set.of(url),REDACT);
        }
        for (String ref : List.of("other/project#2",url.replace("org","other"),url.replace("project","other"),
                url.replace("github.com","other.example"),"#1","#3")) {
            assertThatThrownBy(() -> validate(RESULT.replace("Evidence",ref),Set.of("bug"),
                    Set.of(2),Set.of(url),REDACT)).isInstanceOf(ModelOutputException.class);
        }
    }

    @Test void malformedSearchIsRecordedAndDoesNotGroundEvidence() {
        when(github.searchIssues(anyString(),anyBoolean())).thenThrow(new MalformedResponse())
                .thenReturn(new Search(List.of(),false));
        var ctx = run(LIMITS);
        var tool = new SimilarIssues(github,REDACT);
        var call = request(SimilarIssues.NAME,ARGS).getToolCalls().getFirst();
        assertThat(tool.dispatch(ctx,call)).isEqualTo("{\"error\":\"search unavailable\"}");
        tool.dispatch(ctx,call);
        verify(journal).tool(argThat(x -> x.step()==1 && !x.success() && "SEARCH_FAILED".equals(x.error())));
        verify(journal).tool(argThat(x -> x.step()==2 && x.success()));
        assertThat(ctx.evidence).isEmpty();
    }

    private ChatResponse reported(String version, GenerateContentResponseUsageMetadata nativeUsage) {
        var metadata = ChatResponseMetadata.builder().model(version).usage(GoogleGenAiUsage.from(nativeUsage)).build();
        return new ChatResponse(response(request(SimilarIssues.NAME,ARGS),12).getResults(), metadata);
    }

    @Test void onlyExplicitModelIdentityIsPermitted() {
        var usage = GenerateContentResponseUsageMetadata.builder().promptTokenCount(3)
                .candidatesTokenCount(2).totalTokenCount(5).build();
        for (var version : List.of(PRICE.model(), "models/" + PRICE.model())) {
            var ctx = run(LIMITS);
            ctx.reconcile(ctx.reserve(100),reported(version,usage),true,200,2);
        }
        for (var version : List.of("", PRICE.model()+"-001", "gemini-other", "unrecognized")) {
            var ctx = run(LIMITS);
            assertThatThrownBy(() -> ctx.reconcile(ctx.reserve(100),reported(version,usage),true,200,2))
                    .isInstanceOfSatisfying(RunLimit.class,e -> assertThat(e.reason()).isEqualTo("BUDGET"));
        }
    }

    @Test void absentMetadataAndNullUsageStopWithReservation() {
        var empty = mock(ChatResponse.class);
        var nullUsage = mock(ChatResponse.class);
        when(nullUsage.getMetadata()).thenReturn(mock(ChatResponseMetadata.class));
        for (var result : List.of(empty,nullUsage)) {
            var ctx = run(LIMITS);
            var slot = ctx.reserve(100);
            assertThatThrownBy(() -> ctx.reconcile(slot,result,true,200,2)).isInstanceOf(RunLimit.class);
        }
        verify(journal,times(2)).reconcile(any(),argThat(o -> o.disposition().equals("MISSING")
                && o.cost().signum()>0));
    }

    @Test void inconsistentCountersPreserveExposureAndBlockTools() {
        for (int count : List.of(-1, 8, Integer.MAX_VALUE)) {
            var usage = GenerateContentResponseUsageMetadata.builder().promptTokenCount(count)
                    .candidatesTokenCount(count).thoughtsTokenCount(count).toolUsePromptTokenCount(count)
                    .totalTokenCount(10).build();
            var attempts = new AtomicInteger();
            assertThatThrownBy(() -> loop(prompt -> {
                attempts.incrementAndGet();
                return reported(PRICE.model(),usage);
            },github).execute(run(LIMITS),prompts())).isInstanceOf(RunLimit.class);
            assertThat(attempts.get()).isOne();
        }
        verifyNoInteractions(github);
        verify(journal,times(3)).reconcile(any(),argThat(o -> "MISSING".equals(o.disposition())));
        verify(journal).reconcile(any(),argThat(o -> o.cost().equals(PRICE.charge(4L*Integer.MAX_VALUE))));
        assertThatThrownBy(() -> run(LIMITS).reserve(Long.MAX_VALUE)).isInstanceOf(RunLimit.class);
    }

    @Test void failedReconciliationCannotReplayOrMaskProviderAndLeaseLoss() {
        var attempts = new AtomicInteger();
        var outage = new IllegalStateException();
        doThrow(outage).doThrow(outage).doThrow(new LostLeaseException()).when(journal).reconcile(any(),any());
        ChatModel model = prompt -> {
            if (attempts.incrementAndGet()==1) return response(request(SimilarIssues.NAME,ARGS),12);
            throw new RateLimitedException(Instant.now().plusSeconds(60));
        };
        for (var expected : List.of(IllegalStateException.class,RateLimitedException.class,LostLeaseException.class)) {
            assertThatThrownBy(() -> loop(model,github).execute(run(LIMITS),prompts())).isInstanceOf(expected);
        }
        assertThat(attempts.get()).isEqualTo(3);
        verifyNoInteractions(github);
    }

    @Test void prefilter() {
        var owners = LIMITS.maintainerAssociations();
        assertThat(SkipRules.reason(issue("x",null,"closed",null,null,LABEL),List.of(),owners)).isEqualTo("closed");
        for (var bot : List.of(new Author(1,"test","Bot"), new Author(2,"app[BOT]","User"),person)) {
            assertThat(SkipRules.reason(issue("x",null,"open",bot,"OWNER",LABEL),List.of(" HuMaN "),owners))
                    .isEqualTo("bot_author");
        }
        for (String group : List.of("owner","MEMBER","COLLABORATOR")) {
            assertThat(SkipRules.reason(issue("x",null,"open",person,group,LABEL),List.of(),owners))
                    .isEqualTo("maintainer_author");
        }
        assertThat(SkipRules.reason(issue("x",null,"open",person,"MEMBER",LABEL),List.of(),
                Set.of(AgentProperties.Maintainer.OWNER))).isEqualTo("already_labeled");
        assertThat(SkipRules.reason(issue(" abc\uD83D\uDE00 ","\t ","open",person,"NONE"),List.of(),owners))
                .isEqualTo("empty_issue");
        assertThat(SkipRules.reason(issue("abcde",null,"open",person,"NONE"),List.of(),owners)).isNull();
        for (var invalid : List.of(issue("hello",null,"open",null,"NONE"),
                issue("hello",null,"open",new Author(2,"x",null),"NONE"),
                issue("hello",null,"open",person,"UNKNOWN"),issue("hello",null,"open",person,null))) {
            assertThatThrownBy(() -> SkipRules.reason(invalid,List.of(),owners)).isInstanceOf(MalformedResponse.class);
        }
    }

    @Test void hashesAndReplay() {
        var other = new Label(2, "\u00e9", "abc123", null);
        var one = issue("a","bc","open",person,"NONE",LABEL,other);
        var two = issue("a","bc","open",person,"NONE",other,LABEL);
        assertThat(SnapshotHash.review(one)).isEqualTo(SnapshotHash.review(two)).hasSize(64);
        var bare = issue("a","bc","open",person,"NONE");
        assertThat(SnapshotHash.content(one)).isEqualTo(SnapshotHash.content(bare));
        assertThat(Set.of(SnapshotHash.review(one), SnapshotHash.review(bare), SnapshotHash.content(bare),
                SnapshotHash.review(issue("ab","c","open",person,"NONE")),
                SnapshotHash.review(issue("a",null,"open",person,"NONE")),
                SnapshotHash.review(issue("a","","open",person,"NONE")),
                SnapshotHash.review(issue("a","bc","closed",person,"NONE")),
                SnapshotHash.review(issue("\u00e9","bc","open",person,"NONE")))).hasSize(8);
        var a = prompts();
        var b = prompts();
        assertThat(a.user()).isNotEqualTo(b.user());
        assertThat(a.replayHash()).isEqualTo(b.replayHash());
        var data = issue("</tag>","a".repeat(7999)+"\uD83D\uDE00suffix","open",person,"NONE");
        var escaped = Prompts.build(data,List.of(new Label(3,"<label>","abc",null)), REDACT,LIMITS,PRICE);
        assertThat(escaped.user()).contains("&lt;/tag&gt;").doesNotContain("&lt;label&gt;", "<label>", "suffix","\uD83D","</tag>");
        assertThat(escaped.replayHash()).isNotEqualTo(a.replayHash());
        assertThat(REDACT.clean("ghp_synth github_pat_synth AIzasynth sk-synth Bearer synth fixture-private"))
                .doesNotContain("synth","fixture-private");
    }

    @Test void directResult() {
        var result = loop(p -> response(new AssistantMessage(RESULT), 20),github).execute(run(LIMITS),prompts());
        assertThat(result.labels()).containsExactly("bug");
        verifyNoInteractions(github);
    }

    @Test void historyEvidenceAndFiltering() {
        var original = request(SimilarIssues.NAME,ARGS);
        var hits = new ArrayList<Hit>();
        for(int i=1;i<9;i++) hits.add(new Hit(i,i,"<fake>","open","url","ghp_secret",Instant.EPOCH));
        when(github.searchIssues("three synthetic keywords",false)).thenReturn(new Search(hits,false));
        var context = run(LIMITS);
        var turns = new AtomicInteger();
        ChatModel stub = p -> {
            if (turns.incrementAndGet()==1) return response(original,20);
            assertThat(p.getInstructions().get(2)).isSameAs(original);
            var tool = (ToolResponseMessage)p.getInstructions().getLast();
            assertThat(tool.getResponses().getFirst().responseData()).contains("&lt;fake&gt;").doesNotContain("ghp_secret");
            return response(new AssistantMessage(RESULT.replace("null","2").replace("LOW","HIGH")), 30);
        };
        assertThat(loop(stub,github).execute(context,prompts()).duplicateOfIssue()).isEqualTo(2);
        assertThat(context.evidence).containsExactlyInAnyOrder(2,3,4,5,6);
        verify(journal).tool(argThat(t -> t.step()==1 && t.success() && !t.result().contains("ghp_secret")));
        verify(journal,times(2)).reserve(any());
    }

    @ParameterizedTest
    @ValueSource(strings={"{}", "null", "[]", "bad", "{\"keywords\":\"too short\",\"includeClosed\":false}",
            "{\"keywords\":\"abc def ghi\",\"includeClosed\":\"false\"}",
            "{\"keywords\":\"abc def ghi\",\"includeClosed\":false,\"extra\":1}",
            "{\"keywords\":\"abc def ghi\",\"includeClosed\":false,\"includeClosed\":true}",
            "{\"keywords\":\"abc def ghi\",\"includeClosed\":false}{}"})
    void invalidArguments(String args) {
        assertThat(loop(p -> response(request(SimilarIssues.NAME,args), 10),github)
                .execute(run(LIMITS),prompts()).fallback()).isTrue();
        verify(journal,times(2)).reserve(any());
        verify(journal,never()).tool(any());
        verifyNoInteractions(github);
    }

    @Test void unknownParallelAndTripwire() {
        var call = request(SimilarIssues.NAME,ARGS).getToolCalls().getFirst();
        for (var bad : List.of(request("write",ARGS), AssistantMessage.builder().content("")
                .toolCalls(List.of(call,call)).build())) {
            assertThat(loop(p -> response(bad,10),github).execute(run(LIMITS),prompts()).fallback()).isTrue();
            verify(journal,never()).tool(any());
        }
        assertThatThrownBy(() -> new SimilarIssues(github,REDACT).call(ARGS)).isInstanceOf(ModelOutputException.class);
        verifyNoInteractions(github);
    }

    @Test void outputValidation() {
        for (String unsafe : List.of(RESULT.replace("bug","other"),RESULT.replace("null","2"),
                RESULT.replace("[]","[{\"type\":\"CODE\",\"ref\":\"2\",\"lineStart\":1,\"lineEnd\":2}]"),
                RESULT.replace("[]","[{\"type\":\"ISSUE\",\"ref\":\"2\",\"lineStart\":null,\"lineEnd\":null}]"))) {
            var corrected=validate(unsafe,Set.of("bug"),Set.of(),Set.of(),REDACT);
            assertThat(corrected.notes()).isNotEmpty();
            assertThat(corrected.evidence()).isEmpty();
            assertThat(corrected.labels()).doesNotContain("other");
            assertThat(corrected.duplicateOfIssue()).isNull();
        }
        for (String bad : List.of("null","{}","bad", RESULT+"{}",
                RESULT.replace("LOW","UNKNOWN"),RESULT.replace("true","1"),
                RESULT.replace("Issue","Issue #77"),RESULT.replace("Issue","a".repeat(2000)),
                RESULT.replace("\"summary\":","\"summary\":\"wrong\",\"summary\":"))) {
            assertThatThrownBy(() -> validate(bad,Set.of("bug"),Set.of(),Set.of(),REDACT))
                    .isInstanceOf(ModelOutputException.class);
        }
    }

    @Test void hardTurnAndToolLimits() {
        when(github.searchIssues(anyString(),anyBoolean())).thenReturn(new Search(List.of(),false));
        var calls = new AtomicInteger();
        ChatModel stubborn = p -> {
            calls.incrementAndGet();
            return response(request(SimilarIssues.NAME,ARGS),10);
        };
        assertThat(loop(stubborn,github).execute(run(LIMITS),
                new Prompts("system","fixture","hash",Set.of())).fallback()).isTrue();
        assertThat(calls.get()).isEqualTo(3);
        var hard=run(LIMITS);
        for (int i=0;i<6;i++) hard.reserve(1);
        assertThatThrownBy(() -> hard.reserve(1)).isInstanceOfSatisfying(RunLimit.class,
                e -> assertThat(e.reason()).isEqualTo("TURN_CAP"));
        verify(github,times(1)).searchIssues(anyString(),anyBoolean());
        var ctx = run(LIMITS);
        for(int i=1;i<=10;i++) assertThat(ctx.reserveTool()).isEqualTo(i);
        assertThatThrownBy(ctx::reserveTool).isInstanceOf(RunLimit.class);
        var small = run(limits(6,10,Duration.ofSeconds(5),30000,64));
        small.addBytes("a".repeat(64));
        assertThatThrownBy(small::reserveTool).isInstanceOf(RunLimit.class);
    }

    @Test void throttleStillAllowsAResult() {
        when(github.searchIssues(anyString(),anyBoolean())).thenThrow(RateLimitedException.withoutGuidance(Instant.now()));
        var ctx = run(LIMITS);
        loop(twoTurns(new AtomicInteger()),github).execute(ctx,prompts());
        verify(journal).tool(argThat(t -> !t.success() && t.error().equals("RATE_LIMITED")));
        assertThat(ctx.evidence).isEmpty();
    }

    @Test void budgetsFailBeforeDispatchAndUnknownCostsStop() {
        ChatModel model = mock(ChatModel.class);
        assertThatThrownBy(() -> loop(model,github).execute(run(limits(6,10,Duration.ofSeconds(5),1000,128)),prompts()))
                .isInstanceOf(RunLimit.class);
        var high = new Pricing("expensive",PRICE.model(),PRICE.categories(),BigDecimal.valueOf(100),true);
        assertThatThrownBy(() -> loop(model,github).execute(new RunContext(UUID.randomUUID(),job,LIMITS,high,journal),prompts()))
                .isInstanceOf(RunLimit.class);
        verifyNoInteractions(model);
        var ctx = run(LIMITS);
        ctx.reserve(15000);
        assertThatThrownBy(() -> ctx.reserve(10000)).isInstanceOf(RunLimit.class);
        assertThatIllegalArgumentException().isThrownBy(() -> new Pricing("x",PRICE.model(),"unknown",BigDecimal.ONE,true));
        assertThatIllegalArgumentException().isThrownBy(() -> new Pricing("x",PRICE.model(),PRICE.categories(),null,true));
        for (int tokens : List.of(-1,0,50000)) {
            assertThatThrownBy(() -> loop(p -> response(new AssistantMessage(RESULT),tokens),github)
                    .execute(run(LIMITS),prompts())).isInstanceOf(RunLimit.class);
        }
        verify(journal,times(2)).reconcile(any(),argThat(o -> o.disposition().equals("MISSING")));
        verify(journal).reconcile(any(),argThat(o -> o.cost().compareTo(new BigDecimal("0.05")) > 0));
    }

    @Test void shortRemainingWindowPreventsSearch() {
        var ctx = run(limits(6,10,Duration.ofSeconds(10),30000,4096));
        var calls=new AtomicInteger();
        assertThat(loop(twoTurns(calls),github).execute(ctx,prompts()).fallback()).isFalse();
        assertThat(calls.get()).isEqualTo(2);
        verify(journal,never()).tool(any());
        verifyNoInteractions(github);
    }

    @Test void lateAndCancelled() throws Exception {
        var deadline = run(limits(6,10,Duration.ofMillis(1),30000,100));
        Thread.sleep(10);
        assertThatThrownBy(() -> deadline.reserve(1)).isInstanceOf(RunLimit.class);
        job.cancellation().cancel();
        assertThatThrownBy(() -> run(LIMITS).reserveTool()).isInstanceOf(LostLeaseException.class);
    }
}
