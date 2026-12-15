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

    public TriageResult execute(RunContext run, Prompts prompts) {
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage(prompts.system()));
        history.add(new UserMessage(prompts.user()));
        long bytes = Json.bytes(prompts.system()) + Json.bytes(prompts.user()) + 1024;
        for (int i = 0; i < run.limits.maxModelTurns(); i++) {
            run.check();
            boolean finalOnly = run.lastSlot() || !run.evidence.isEmpty();
            var options = GoogleGenAiChatOptions.builder().model(run.pricing.model())
                    .temperature(run.limits.temperature().doubleValue()).maxOutputTokens(run.limits.maxOutputTokens())
                    .includeExtendedUsageMetadata(true);
            if (finalOnly) options.responseMimeType("application/json");
            else options.toolCallbacks(search);
            var request = new Prompt(List.copyOf(history), options.build());
            var reservation = run.reserve(bytes + (finalOnly ? 0 : Json.bytes(SimilarIssues.SCHEMA) + 256));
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
                    LoggerFactory.getLogger(AgentLoop.class).warn(
                            "Provider failure with incomplete reconciliation run={} turn={}", run.runId, reservation.turn());
                }
                throw provider;
            }
            run.reconcile(reservation, response, invocation.sent.get(), invocation.status,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            if (response == null || response.getResults().size() != 1) throw new ModelOutputException();
            var generation = response.getResult();
            if (!"STOP".equals(generation.getMetadata().getFinishReason())) throw new ModelOutputException();
            var assistant = generation.getOutput();
            if (!assistant.hasToolCalls()) {
                var result = TriageResult.parse(assistant.getText(), prompts.allowed(), run.evidence, run.issueUrls, redactor);
                run.check();
                return result;
            }
            if (i + 1 == run.limits.maxModelTurns()) {
                throw run.stop(RunLimit.Reason.TURN_CAP);
            }
            if (finalOnly || assistant.getToolCalls().size() != 1) throw new ModelOutputException();
            var call = assistant.getToolCalls().getFirst();
            if (call.id() != null && call.id().length() > 256) throw new ModelOutputException();
            String result = search.dispatch(run, call);
            history.add(assistant);
            history.add(ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse(call.id(), call.name(), result))).build());
            bytes += Json.bytes(call.arguments()) + Json.bytes(result) + 768;
            if (assistant.getText() != null) bytes += Json.bytes(assistant.getText());
        }
        throw run.stop(RunLimit.Reason.TURN_CAP);
    }
}
