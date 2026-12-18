package com.akshay.triageagent.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.queue.LostLeaseException;
import com.akshay.triageagent.queue.RateLimitedException;
import com.akshay.triageagent.queue.RetryableException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;

public final class AgentLoop {
    private final BiFunction<Prompt, GeminiTransport.Invocation, ChatResponse> model;
    private final SimilarIssues search;
    private final SearchCode code=new SearchCode();
    private enum State { COLLECT_EVIDENCE, FINAL_ONLY, REPAIR_ONLY, TERMINAL }
    private final Redactor redactor;

    public AgentLoop(GeminiTransport transport, GithubReader github, Redactor redactor) {
        this(transport::call, github, redactor);
    }

    // Deterministic ChatModel boundary for tests.
    AgentLoop(ChatModel stub, GithubReader github, Redactor redactor) {
        this((prompt, invocation) -> {
            invocation.sent.set(true);
            return stub.call(prompt);
        }, github, redactor);
    }

    private AgentLoop(BiFunction<Prompt, GeminiTransport.Invocation, ChatResponse> model,
                      GithubReader github, Redactor redactor) {
        this.model = model;
        this.search = new SimilarIssues(github, redactor);
        this.redactor = redactor;
    }

    public ValidatedResult execute(RunContext run, Prompts prompts) {
        return execute(run,prompts,List.of());
    }

    public ValidatedResult execute(RunContext run, Prompts prompts,List<List<String>> groups) {
        State state=State.COLLECT_EVIDENCE;
        boolean issuesUsed=false,codeUsed=false;
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage(prompts.system()));
        history.add(new UserMessage(prompts.user()));
        long bytes = Json.bytes(prompts.system()) + Json.bytes(prompts.user()) + 1024;
        for (int i = 0; i < run.limits.maxModelTurns(); i++) {
            run.check();
            boolean issues=!issuesUsed && run.remaining()>=TimeUnit.SECONDS.toNanos(20);
            boolean source=!codeUsed;
            long requestBytes=bytes+(issues ? Json.bytes(SimilarIssues.SCHEMA)+256 : 0)
                    +(source ? Json.bytes(SearchCode.SCHEMA)+256 : 0);
            if (state==State.COLLECT_EVIDENCE && (!run.canCollectAndAnswer(requestBytes,bytes) || !issues && !source))
                state=State.FINAL_ONLY;
            boolean finalOnly=state!=State.COLLECT_EVIDENCE;
            var options = GoogleGenAiChatOptions.builder().model(run.pricing.model())
                    .temperature(run.limits.temperature().doubleValue()).maxOutputTokens(run.limits.maxOutputTokens())
                    .includeExtendedUsageMetadata(true);
            if (finalOnly) options.responseMimeType("application/json");
            else if (issues && source) options.toolCallbacks(search,code);
            else if (issues) options.toolCallbacks(search);
            else options.toolCallbacks(code);
            var request = new Prompt(List.copyOf(history), options.build());
            var reservation = run.reserve(finalOnly ? bytes : requestBytes);
            var invocation = new GeminiTransport.Invocation(run, reservation.input());
            ChatResponse response = null;
            long start = System.nanoTime();
            RuntimeException classified=null;
            boolean lost=false;
            try {
                run.check();
                response = model.apply(request, invocation);
                checkEnvelope(response);
            } catch (LostLeaseException revoked) {
                lost=true;
                throw revoked;
            } catch (ProviderFailure | RateLimitedException | RetryableException | RunLimit known) {
                classified=known;
                throw known;
            } finally {
                if (!lost) {
                    try {
                        run.reconcile(reservation,response,invocation.sent.get(),invocation.status,
                                TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
                    } catch (DataAccessException | TransactionException | IllegalStateException database) {
                        run.job.check();
                        if (classified==null || classified instanceof RunLimit limit && !limit.integrityFailure())
                            throw database;
                        LoggerFactory.getLogger(AgentLoop.class).warn(
                                "Provider failure with incomplete reconciliation run={} turn={}",run.runId,reservation.turn());
                    }
                }
            }
            var generation=response.getResult();
            var assistant=generation.getOutput();
            String finish=generation.getMetadata().getFinishReason();
            run.check();

            java.util.function.Supplier<String> dispatch;
            AssistantMessage.ToolCall call;
            int historyGrowth;
            try {
                if ("MAX_TOKENS".equals(finish)) throw new ModelOutputException();
                if (!assistant.hasToolCalls()) {
                    var result=new OutputValidator(run,run.repository,redactor)
                            .validate(TriageResult.parse(assistant.getText()),prompts.allowed(),groups);
                    run.check();
                    state=State.TERMINAL;
                    return result;
                }
                if (finalOnly || assistant.getToolCalls().size()!=1) throw new ModelOutputException();
                call=assistant.getToolCalls().getFirst();
                if (call==null || call.id()!=null && (call.id().length()>256 || call.id().isBlank()
                        || call.id().codePoints().anyMatch(Character::isISOControl)
                        || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(call.id())))
                    throw new ModelOutputException();
                if (issues && SimilarIssues.NAME.equals(call.name())) {
                    dispatch=search.prepare(run,call);
                } else if (source && SearchCode.NAME.equals(call.name())) {
                    dispatch=code.prepare(run,call,redactor);
                } else throw new ModelOutputException();
                int args=Json.bytes(Json.encode(call.arguments()));
                int id=Json.bytes(Json.encode(call.id()));
                int content=Json.bytes(Json.encode(assistant.getText()));
                int meta=Json.bytes(Json.encode(assistant.getMetadata()));
                if (args>RunContext.ARGUMENT || id>RunContext.ID || content>RunContext.TEXT || meta>RunContext.METADATA)
                    throw run.stop(RunLimit.Reason.BUDGET);
                historyGrowth=args+id+content+meta+RunContext.ENVELOPE;
            } catch (ModelOutputException rejected) {
                run.check();
                if (state==State.REPAIR_ONLY || i+1==run.limits.maxModelTurns())
                    return ValidatedResult.human(state==State.REPAIR_ONLY?"INVALID_REPAIR":"INVALID_ANSWER");
                state=State.REPAIR_ONLY;
                String reason="INVALID_ANSWER: Return corrected JSON with grounded evidence and nonblank safe prose.";
                history.add(new UserMessage(reason));
                bytes+=Json.bytes(reason)+256;
                continue;
            }

            // External work and journaling are outside the content exception boundary.
            if (SimilarIssues.NAME.equals(call.name())) issuesUsed=true;
            else codeUsed=true;
            String result=dispatch.get();
            history.add(assistant);
            history.add(ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse(call.id(), call.name(), result))).build());
            bytes += historyGrowth + Json.bytes(Json.encode(result));
        }
        throw run.stop(RunLimit.Reason.TURN_CAP);
    }

    // Only inspect the envelope here. Content is interpreted after durable accounting.
    private static void checkEnvelope(ChatResponse response) {
        if (response==null || response.getResults()==null || response.getResults().size()!=1
                || response.getResult()==null || response.getResult().getMetadata()==null)
            throw new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
        var generation=response.getResult();
        switch (generation.getMetadata().getFinishReason()) {
            case null -> throw new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
            case "SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "RECITATION", "IMAGE_SAFETY" ->
                    throw new ProviderFailure(ProviderFailure.Kind.PROVIDER_REFUSAL);
            case "STOP", "MAX_TOKENS" -> { }
            default -> throw new ProviderFailure(ProviderFailure.Kind.UNSUPPORTED_FINISH);
        }
        if (generation.getOutput()==null) throw new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
    }
}
