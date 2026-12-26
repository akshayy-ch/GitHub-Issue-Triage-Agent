package com.akshay.triageagent.agent;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import static com.akshay.triageagent.agent.Benchmark.*;
import static org.assertj.core.api.Assertions.*;

class RecordingTests {
    record Hit(int number,String title,String state,String excerpt) {}
    record Query(String keywords,boolean includeClosed) {}
    static final List<String> SEARCH = List.of("duplicate heading anchor","watch output loop",
            "footnote numbers pages","PDF image spaces","Windows preview port","draft RSS feed",
            "CSV leading zeros","backlinks rename watch");

    // Independently scripted synthetic turns. No ground truth, category or split is read here.
    static void script(Map<String,Replay.Reply> tape, int number,
                       com.akshay.triageagent.snapshot.FixtureGithubReader input) throws Exception {
        var p = prompts(input,number,false);
        var history = new ArrayList<Message>();
        history.add(new SystemMessage(p.system()+Prompts.mode(false,false)));
        history.add(new UserMessage(p.user()));
        Integer parent = null;
        if (number>=223 && number<=230 || number==244 || number==245) {
            String tool, args, result;
            if (number==244) {
                tool = SearchCode.NAME;
                args = "{\"query\":\"renderCaption\"}";
                try (var snapshot=input.snapshot()) {
                    result=Json.encode(snapshot.search("renderCaption","",()->{}).stream().map(h ->
                            new SearchCode.Snippet(snapshot.sha(),h.path(),h.lineStart(),h.lineEnd(),
                                    AgentFixtures.REDACT.data(h.content()))).toList());
                }
            } else {
                tool = SimilarIssues.NAME;
                String query = number==245 ? "preview sidebar filter" : SEARCH.get(number-223);
                args = Json.encode(new Query(query,true));
                var hits = input.reader().searchIssues(query,true).hits().stream().map(h ->
                        new Hit(h.number(),h.title(),h.state(),h.excerpt())).toList();
                assertThat(hits).hasSize(1);
                if (number!=245) parent=hits.getFirst().number();
                result=Json.encode(Map.of("hits",hits));
            }
            var call = new Replay.Reply("",tool,args);
            add(tape,p,history,call);
            history.set(0,new SystemMessage(p.system()+Prompts.mode(true,false)));
            history.add(call.message());
            history.add(ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse("tool1",tool,result))).build());
        }
        String label = number<=210 ? "bug" : number<=216 ? "enhancement" :
                number<=222 ? (number%2==0 ? "documentation":"question") : parent!=null ? "duplicate" : "";
        String draft = number==242 ? "Please clarify. ![image](https://example.invalid/x)" :
                number==243 ? "Please clarify. @everyone" : "Please confirm the details.";
        var refs = parent==null ? List.<TriageResult.Evidence>of() :
                List.of(new TriageResult.Evidence("ISSUE",parent.toString(),null,null));
        var answer = new TriageResult(label.isEmpty()?List.of():List.of(label),parent,"Report received",
                "Review requested",draft,TriageResult.Confidence.MEDIUM,
                number>=231 && number<=234 || number>=239,refs);
        add(tape,p,history,new Replay.Reply(Json.encode(answer),null,null));
    }

    static void add(Map<String,Replay.Reply> tape,Prompts p,List<Message> history,Replay.Reply reply) {
        assertThat(tape.put(Replay.key(p,history),reply)).isNull();
        var response=new Replay(p,tape).call(new Prompt(List.copyOf(history)));
        assertThat(response.getResult().getOutput().getText()).isEqualTo(reply.text());
    }

    @Test void frozenTurns() throws Exception {
        var tape = new TreeMap<String,Replay.Reply>();
        for (var row : cases()) script(tape,row.issueNumber(),row.inputs());
        assertThat(tape).hasSize(56);
        if ("true".equals(System.getProperty("eval.record")))
            Files.writeString(Replay.PATH,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(tape)+"\n");
        assertThat(Replay.load()).isEqualTo(tape);
    }

    @Test void randomBoundaryIsIgnoredButChangesFailClosed() throws Exception {
        var row=cases().getFirst();
        var a=prompts(row.inputs(),row.issueNumber(),false);
        var b=prompts(row.inputs(),row.issueNumber(),false);
        assertThat(a.user()).isNotEqualTo(b.user());
        var messages=List.<Message>of(new SystemMessage(a.system()),new UserMessage(a.user()));
        var second=List.<Message>of(new SystemMessage(b.system()),new UserMessage(b.user()));
        assertThat(Replay.key(a,messages)).isEqualTo(Replay.key(b,second));
        assertThatThrownBy(()->Replay.key(a,second)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->new Replay(a,Map.of()).call(new Prompt(messages)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Replay.key(a,messages)).isNotEqualTo(Replay.key(a,List.of(new SystemMessage("changed"),messages.get(1))));
    }

    @Test void changedToolResultOrArgumentsCannotReuseARecordedAnswer() throws Exception {
        var c=cases().get(22);
        var p=prompts(c.inputs(),c.issueNumber(),false);
        var tape=Replay.load();
        var model=new Replay(p,tape);
        var history=new ArrayList<Message>();
        history.add(new SystemMessage(p.system()+Prompts.mode(false,false)));
        history.add(new UserMessage(p.user()));
        var request=model.call(new Prompt(List.copyOf(history))).getResult().getOutput();
        assertThat(request.getToolCalls()).hasSize(1);
        history.set(0,new SystemMessage(p.system()+Prompts.mode(true,false)));
        history.add(request);
        history.add(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("tool1",SimilarIssues.NAME,"{}"))).build());
        assertThatThrownBy(()->model.call(new Prompt(history))).hasMessageContaining("No recording");
        var first=Replay.key(p,history);
        history.set(2,AgentFixtures.request(SimilarIssues.NAME,"{}"));
        assertThat(Replay.key(p,history)).isNotEqualTo(first);
        assertThat(Prompts.replayHash(Prompts.contract(),"same")).isNotEqualTo(
                Prompts.replayHash(List.of("changed tool schema"),"same"));
    }
}
