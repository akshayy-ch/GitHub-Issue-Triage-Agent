package com.akshay.triageagent.agent;

import com.akshay.triageagent.github.*;
import com.akshay.triageagent.queue.*;
import com.akshay.triageagent.snapshot.*;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.*;
import static com.akshay.triageagent.agent.AgentFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class M6AgentTests {
    private static final String SHA="c".repeat(40);
    private static final String QUERY="{\"query\":\"Parse\",\"pathPrefix\":\"src\"}";
    private final GithubReader github=mock(GithubReader.class);
    private final RunJournal journal=mock(RunJournal.class);
    private final RepositorySnapshotManager.Handle handle=mock(RepositorySnapshotManager.Handle.class);
    private final RunContext ctx=new RunContext(UUID.randomUUID(),job(),LIMITS,PRICE,journal,handle,"org/project");
    private final AtomicInteger turns=new AtomicInteger();

    @ParameterizedTest @ValueSource(booleans={true,false})
    void sequentialEvidenceAndOpaqueHistory(boolean codeFirst) throws IOException {
        when(handle.sha()).thenReturn(SHA);
        when(handle.search(eq("Parse"),eq("src"),any())).thenReturn(List.of(
                new CodeIndex.Hit("src/A.java",1,2,"Parse <attack>\nghp_synthetic"),
                new CodeIndex.Hit("src/A.java",8,10,"Parse again")));
        when(github.searchIssues(anyString(),anyBoolean())).thenReturn(new GithubResponses.Search(List.of(),false));
        var issue=request(SimilarIssues.NAME,ARGS);
        var code=request(SearchCode.NAME,QUERY);
        var first=codeFirst?code:issue;
        var second=codeFirst?issue:code;
        var answer=loop(p -> {
            int n=turns.incrementAndGet();
            if (n==1) return response(first,12);
            assertThat(p.getInstructions().get(2)).isSameAs(first);
            if (n==2) return response(second,12);
            assertThat(p.getInstructions().get(4)).isSameAs(second);
            return response(new AssistantMessage(RESULT.replace("[]","""
                    [{"type":"CODE","ref":"src/A.java","lineStart":1,"lineEnd":2},
                     {"type":"CODE","ref":"src/A.java","lineStart":1,"lineEnd":8}]
                    """)),12);
        },github).execute(ctx,prompts());
        assertThat(answer.evidence()).containsExactly(new ValidatedResult.Evidence("CODE","src/A.java",1,2,SHA));
        verify(journal).tool(argThat(x->x.name().equals("searchCode") && x.result().contains("&lt;attack&gt;")
                && !x.result().contains("ghp_synthetic")));
        verify(journal,times(3)).reserve(any());
        assertThat(turns.get()).isEqualTo(3);
    }

    @Test void unavailableCannotDispatchAgain() {
        assertThatThrownBy(()->loop(p->response(request(SearchCode.NAME,QUERY),12),github)
                .execute(ctx,prompts())).isInstanceOf(ModelOutputException.class);
        verify(journal).tool(argThat(t->!t.success() && t.error().equals("CODE_UNAVAILABLE")));
        assertThat(ctx.snippets).isEmpty();
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void repairOnce(boolean valid) {
        var result=loop(p->{
            if (turns.incrementAndGet()==1) return response(new AssistantMessage("bad-private-content"),12);
            assertThat(p.getInstructions().toString()).doesNotContain("bad-private-content");
            return response(new AssistantMessage(valid?RESULT:"bad-again"),12);
        },github).execute(ctx,prompts());
        assertThat(result.fallback()).isEqualTo(!valid);
        assertThat(turns.get()).isEqualTo(2);
        verify(journal,times(2)).reconcile(any(),any());
        if (!valid) {
            assertThat(result.labels()).isEmpty();
            assertThat(result.needsHumanTriage()).isTrue();
            assertThat(result.draftComment()).isEmpty();
        }
    }

    @Test void unavailableRepairSlotAndAccounting() {
        var one=limits(1,10,java.time.Duration.ofSeconds(60),30000,16384);
        var run=new RunContext(UUID.randomUUID(),job(),one,PRICE,journal);
        var result=loop(p->{turns.incrementAndGet(); return response(new AssistantMessage("{}"),12);},github)
                .execute(run,prompts());
        assertThat(result.fallback()).isTrue();
        assertThat(turns.get()).isOne();
        assertThatThrownBy(()->loop(p->response(new AssistantMessage("{}"),-1),github).execute(ctx,prompts()))
                .isInstanceOfSatisfying(RunLimit.class,limit->assertThat(limit.integrityFailure()).isTrue());
        verify(journal,times(2)).reserve(any());
    }

    @Test void replayBindsRevisionAndPolicy() {
        var hash=Prompts.build(open(),List.of(LABEL),REDACT,LIMITS,PRICE,SHA,List.of(),"org/project").replayHash();
        assertThat(hash).isNotEqualTo(prompts().replayHash());
        assertThat(hash).isNotEqualTo(Prompts.build(open(),List.of(LABEL),REDACT,LIMITS,PRICE,
                SHA,List.of(List.of("bug","question")),"org/project").replayHash());
    }

    @Test void lostDuringRepair() {
        assertThatThrownBy(()->loop(p->{
            if (turns.incrementAndGet()==2) ctx.job.cancellation().cancel();
            return response(new AssistantMessage("bad"),12);
        },github).execute(ctx,prompts())).isInstanceOf(LostLeaseException.class);
        assertThat(turns.get()).isEqualTo(2);
    }

    @Test void lostDuringSearch() throws IOException {
        when(handle.sha()).thenReturn(SHA);
        when(handle.search(any(),any(),any())).thenAnswer(i->{
            ctx.job.cancellation().cancel();
            i.getArgument(2,Runnable.class).run();
            return List.of();
        });
        assertThatThrownBy(()->new SearchCode().dispatch(ctx,request(SearchCode.NAME,QUERY).getToolCalls().getFirst(),REDACT))
                .isInstanceOf(LostLeaseException.class);
        verifyNoInteractions(journal);
    }

    @Test void omittedSnippetCannotGroundEvidence() throws IOException {
        when(handle.sha()).thenReturn(SHA);
        when(handle.search(any(),any(),any())).thenReturn(List.of(new CodeIndex.Hit("src/a",1,1,"<".repeat(4096))));
        String result=new SearchCode().dispatch(ctx,request(SearchCode.NAME,QUERY).getToolCalls().getFirst(),REDACT);
        assertThat(result).isEqualTo("[]");
        assertThat(ctx.snippets).isEmpty();
    }

    @Test void labelsConfidenceAndUnicodeBounds() {
        ctx.evidence.add(2);
        var raw=new TriageResult(List.of(" BUG ","bug","Question","a","b","c","d","e","fake"),2,
                "a".repeat(599)+"\ud801\udc00","Reason","a".repeat(3000),TriageResult.Confidence.LOW,false,List.of());
        var result=new OutputValidator(ctx,"org/project",REDACT).validate(raw,
                Set.of("Bug","Question","a","b","c","d","e"),List.of(List.of("bug","Question")));
        assertThat(result.labels()).containsExactly("Bug","a","b","c","d");
        assertThat(result.duplicateOfIssue()).isNull();
        assertThat(result.summary()).hasSize(599);
        assertThat(result.draftComment()).hasSize(2000);
        assertThat(result.notes()).isNotEmpty();
    }

    @ParameterizedTest @ValueSource(strings={"@everyone","@org/team","hello @user","/close"," \u200b/close",
            "<img src=x>","&lt;img&gt;","![x](https://evil.test)","![x][ref]\n[ref]: https://evil.test",
            "[nested [text]](javascript:bad)","https://github.com/org/projectX/issues/2",
            "https://github.com@evil.test/org/project/issues/2","www.evil.test","\u0060@user\u0060","ghp_example",
            "src/Fake.java:42","#999","fixture-private","https://github.com/org/project/issues/99"})
    void adversarialModelCannotStageUnsafeData(String attack) {
        var validator=new OutputValidator(ctx,"org/project",REDACT);
        var sanitizer=new DraftSanitizer("org/project",REDACT::clean);
        ctx.evidence.add(2);
        String clean=sanitizer.sanitize("Safe.\n"+attack,validator);
        assertThat(sanitizer.sanitize(clean,validator)).isEqualTo(clean);
        assertThat(clean).contains("Safe.").doesNotContain("@","/close","img","evil","ghp_","Fake","999","fixture-private","https:");
        var result=loop(p->response(new AssistantMessage(RESULT.replace("bug","approved-release")
                .replace("\"Please clarify.\"",Json.encode(attack)).replace("null","99")),12),github).execute(ctx,prompts());
        assertThat(result.labels()).isEmpty();
        assertThat(result.duplicateOfIssue()).isNull();
        assertThat(result.needsHumanTriage()).isTrue();
        assertThat(result.draftComment()).doesNotContain("@","/close","img","evil","ghp_","Fake","999","fixture-private","https:");
    }
}
