package com.akshay.triageagent.agent;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.akshay.triageagent.agent.ModelOutputException.Reason;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.Label;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.*;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static com.akshay.triageagent.agent.AgentFixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class RejectionTests {
    private static final String CANARY="sensitive-canary-991";
    private final RunJournal journal=mock(RunJournal.class);
    private final GithubReader reader=mock(GithubReader.class);

    private ChatResponse invalid(Reason reason) {
        var valid=request(SimilarIssues.NAME,ARGS).getToolCalls().getFirst();
        var message=switch(reason) {
            case CALL_COUNT -> AssistantMessage.builder().content("").toolCalls(List.of(valid,valid)).build();
            case CALL_FORBIDDEN,TOOL_UNAVAILABLE -> request(SimilarIssues.NAME,ARGS);
            case TOOL_UNKNOWN -> request(CANARY,ARGS);
            case TOOL_TYPE,ID_INVALID -> AssistantMessage.builder().content("").toolCalls(List.of(
                    new AssistantMessage.ToolCall(reason==Reason.ID_INVALID?CANARY+"\n":"id",
                            reason==Reason.TOOL_TYPE?"bad":"function",SimilarIssues.NAME,ARGS))).build();
            case TOOL_ARGUMENTS -> request(SearchCode.NAME,CANARY);
            case ANSWER_JSON -> new AssistantMessage(CANARY);
            case ANSWER_SIZE -> new AssistantMessage("x".repeat(32769));
            case ANSWER_SCHEMA -> new AssistantMessage(RESULT.replace("\"Please clarify.\"", "null"));
            case CONFIDENCE_INVALID -> new AssistantMessage(RESULT.replace("LOW","BAD"));
            case EVIDENCE_SHAPE -> new AssistantMessage(RESULT.replace("[]","[{}]"));
            case SUMMARY_EMPTY -> new AssistantMessage(RESULT.replace("\"Issue\"","\"\""));
            case RATIONALE_EMPTY -> new AssistantMessage(RESULT.replace("\"Evidence\"","\"\""));
            case DRAFT_EMPTY -> new AssistantMessage(RESULT.replace("true","false").replace("Please clarify.",""));
            case FINISH_LIMIT -> new AssistantMessage(RESULT);
        };
        var response=response(message,12);
        if (reason!=Reason.FINISH_LIMIT) return response;
        return new ChatResponse(List.of(new Generation(message,ChatGenerationMetadata.builder()
                .finishReason("MAX_TOKENS").build())),response.getMetadata());
    }

    @ParameterizedTest @EnumSource(Reason.class)
    void decisiveRejections(Reason reason,CapturedOutput output) {
        int slots=reason==Reason.CALL_FORBIDDEN?1:6;
        var run=new RunContext(UUID.randomUUID(),job(),limits(slots,10,Duration.ofSeconds(
                reason==Reason.TOOL_UNAVAILABLE?15:60),30000,16384),PRICE,journal);
        var count=new AtomicInteger();
        var result=loop(prompt->{
            if (count.incrementAndGet()==1) return invalid(reason);
            assertThat(prompt.getInstructions().getLast().getText()).isEqualTo(Prompts.repair(reason))
                    .doesNotContain(CANARY);
            assertThat(prompt.getInstructions().getFirst().getText()).contains("Repair:");
            return invalid(reason);
        },reader).execute(run,prompts());
        assertThat(result.fallback()).isTrue();
        assertThat(result.draftComment()).isEmpty();
        var notes=run.notesFor(result);
        assertThat(notes.getFirst().code()).isEqualTo(slots==1?"INVALID_ANSWER":"INVALID_REPAIR");
        assertThat(notes.get(1)).isEqualTo(new ValidatedResult.Note("ANSWER",reason.name()+"_T1"));
        assertThat(notes).hasSize(slots==1?2:3);
        if (slots!=1) {
            var repair=switch(reason) {
                case CALL_COUNT,ID_INVALID,TOOL_UNKNOWN,TOOL_TYPE,TOOL_ARGUMENTS,TOOL_UNAVAILABLE -> Reason.CALL_FORBIDDEN;
                default -> reason;
            };
            assertThat(notes.get(2)).isEqualTo(new ValidatedResult.Note("REPAIR",repair.name()+"_T2"));
        }
        assertThat(Json.encode(notes)).doesNotContain(CANARY);
        assertThat(output.getAll()).doesNotContain(CANARY);
        verify(journal,times(slots==1?1:2)).reconcile(any(),any());
        verify(journal,never()).tool(any());
        verifyNoInteractions(reader);
    }

    @Test void repairedRunsAreIsolatedAndBounded() throws Exception {
        try (var executor=Executors.newFixedThreadPool(2)) {
            var barrier=new CyclicBarrier(2);
            var tasks=new ArrayList<Future<?>>();
            for (var reason : List.of(Reason.ANSWER_JSON,Reason.ANSWER_SCHEMA)) {
                tasks.add(executor.submit(()->{
                    var run=new RunContext(UUID.randomUUID(),job(),LIMITS,PRICE,journal);
                    var count=new AtomicInteger();
                    var result=loop(prompt->{
                        if (count.incrementAndGet()==1) return invalid(reason);
                        try { barrier.await(5,TimeUnit.SECONDS); }
                        catch (Exception error) { throw new AssertionError(error); }
                        return response(new AssistantMessage(RESULT),12);
                    },reader).execute(run,prompts());
                    assertThat(result.fallback()).isFalse();
                    var first=new ValidatedResult.Note("ANSWER",reason.name()+"_T1");
                    assertThat(run.notesFor(result)).containsExactly(first);
                    var full=new ValidatedResult(List.of(),null,"ok","ok","",TriageResult.Confidence.LOW,true,
                            List.of(),Collections.nCopies(64,new ValidatedResult.Note("labels","LIMIT")),false);
                    assertThat(run.notesFor(full)).hasSize(64).startsWith(first);
                }));
            }
            for (var task : tasks) task.get(10,TimeUnit.SECONDS);
        }
    }

    @Test void replayBindsEveryContractElement() {
        var original=prompts();
        assertThat(original.user()).isNotEqualTo(prompts().user());
        assertThat(original.replayHash()).isEqualTo(prompts().replayHash());
        var policy=Prompts.contract();
        assertThat(policy).contains(original.system(),SearchCode.DESCRIPTION,SimilarIssues.SCHEMA,
                Prompts.mode(true,true),"validate-v4","plain-text-v3");
        for (int i=0;i<policy.size();i++) {
            var changed=new ArrayList<>(policy);
            changed.set(i,policy.get(i)+"!");
            assertThat(Prompts.replayHash(changed,"same")).isNotEqualTo(Prompts.replayHash(policy,"same"));
        }
        var grouped=Prompts.build(open(),List.of(LABEL,new Label(2,"question","abc123",null)),REDACT,LIMITS,
                PRICE,null,List.of(List.of("BUG","question",CANARY)),null);
        assertThat(grouped.user()).contains("[[\"bug\",\"question\"]]").doesNotContain(CANARY);
        assertThat(TriageResult.parse(RESULT.replace("Please clarify.","")).draftComment()).isEmpty();
    }
}
