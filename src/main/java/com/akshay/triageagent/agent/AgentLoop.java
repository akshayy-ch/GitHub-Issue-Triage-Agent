package com.akshay.triageagent.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.queue.LostLeaseException;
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
            try {
                response = model.apply(request, invocation);
            } catch (LostLeaseException lost) {
                throw lost;
            } catch (RuntimeException provider) {
                try {
                    run.reconcile(reservation, null, invocation.sent.get(), invocation.status,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                } catch (LostLeaseException lost) {
                    throw lost;
                } catch (RuntimeException accounting) {
                    run.job.check();
                    if (provider instanceof RunLimit && !(accounting instanceof RunLimit)) throw accounting;
                    LoggerFactory.getLogger(AgentLoop.class).warn(
                            "Provider failure with incomplete reconciliation run={} turn={}", run.runId, reservation.turn());
                }
                throw provider;
            }
            run.reconcile(reservation, response, invocation.sent.get(), invocation.status,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            if (response == null || response.getResults().size() != 1) throw new ModelOutputException();
            var generation = response.getResult();
            String finish=generation.getMetadata().getFinishReason();
            if (!"STOP".equals(finish) && !"MAX_TOKENS".equals(finish)) throw new ModelOutputException();
            var assistant = generation.getOutput();
            if (assistant==null) throw new ModelOutputException();
            if (!assistant.hasToolCalls() || "MAX_TOKENS".equals(finish)) {
                try {
                    if ("MAX_TOKENS".equals(finish)) throw new ModelOutputException();
                    var result=new OutputValidator(run,run.repository,redactor)
                            .validate(TriageResult.parse(assistant.getText()),prompts.allowed(),groups);
                    run.check();
                    state=State.TERMINAL;
                    return result;
                } catch (ModelOutputException invalid) {
                    run.check();
                    if (state==State.REPAIR_ONLY || i+1==run.limits.maxModelTurns()) {
                        state=State.TERMINAL;
                        return ValidatedResult.human("INVALID_ANSWER");
                    }
                    state=State.REPAIR_ONLY;
                    String reason="INVALID_ANSWER: Return corrected JSON with grounded evidence and nonblank safe prose.";
                    history.add(new UserMessage(reason));
                    bytes+=Json.bytes(reason)+256;
                    continue;
                }
            }
            if (state==State.REPAIR_ONLY) return ValidatedResult.human("INVALID_REPAIR");
            if (i+1==run.limits.maxModelTurns()) throw run.stop(RunLimit.Reason.TURN_CAP);
            if (finalOnly || assistant.getToolCalls().size()!=1) throw new ModelOutputException();
            var call=assistant.getToolCalls().getFirst();
            if (call.id()!=null && call.id().length()>256) throw new ModelOutputException();
            String result;
            if (issues && SimilarIssues.NAME.equals(call.name())) {
                issuesUsed=true;
                result=search.dispatch(run,call);
            } else if (source && SearchCode.NAME.equals(call.name())) {
                codeUsed=true;
                result=code.dispatch(run,call,redactor);
            } else throw new ModelOutputException();
            history.add(assistant);
            history.add(ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse(call.id(), call.name(), result))).build());
            bytes += Json.bytes(call.arguments()) + Json.bytes(result) + 768;
            if (assistant.getText() != null) bytes += Json.bytes(assistant.getText());
        }
        throw run.stop(RunLimit.Reason.TURN_CAP);
    }
}
