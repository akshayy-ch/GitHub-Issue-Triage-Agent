package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.queue.JobContext;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.google.genai.metadata.GoogleGenAiUsage;

public final class AgentFixtures {
    public static final Pricing PRICE = new Pricing("test-v1", GeminiProperties.MODEL, "ALL_TOKENS_UPPER_BOUND_V1",
            BigDecimal.ONE, true);
    public static final AgentProperties LIMITS = limits(6, 10, Duration.ofSeconds(60), 30000, 16384);
    public static final Redactor REDACT = new Redactor("fixture-private");
    public static final Label LABEL = new Label(1, "bug", "abc123", null);
    public static final String RESULT = """
            {"labels":["bug"],"duplicateOfIssue":null,"summary":"Issue","rationale":"Evidence",
             "draftComment":"Please clarify.","confidence":"LOW","needsHumanTriage":true,"evidence":[]}
            """;
    public static final String ARGS = "{\"keywords\":\"three synthetic keywords\",\"includeClosed\":false}";

    public static AgentProperties limits(int turns, int tools, Duration time, int input, int bytes) {
        return new AgentProperties(turns, tools, time, input, new BigDecimal("0.25"), "v2", 2048, bytes,
                Math.min(bytes, 4096), new BigDecimal("0.2"), Set.of(AgentProperties.Maintainer.values()));
    }

    public static JobContext job() {
        return new JobContext(UUID.randomUUID(), UUID.randomUUID(), 1, 1, 4, 1, "fixture/test", new JobContext.Cancellation());
    }

    public static Issue issue(String title, String body, String state, Author user, String association, Label... labels) {
        return new Issue(10, 1, title, body, state, Instant.EPOCH, user, association, List.of(labels), "fixture");
    }

    public static Issue open() {
        return issue("A title","body","open",new Author(42,"user","User"),"NONE");
    }

    public static Prompts prompts() {
        return Prompts.build(open(), List.of(LABEL), REDACT, LIMITS, PRICE);
    }

    public static ChatResponse response(AssistantMessage a, int tokens) {
        var metadata = ChatResponseMetadata.builder().model(GeminiProperties.MODEL);
        if (tokens >= 0) {
            metadata.usage(GoogleGenAiUsage.from(GenerateContentResponseUsageMetadata.builder()
                    .promptTokenCount(tokens).candidatesTokenCount(5).thoughtsTokenCount(2)
                    .totalTokenCount(tokens+7).build()));
        }
        var finish = ChatGenerationMetadata.builder().finishReason("STOP").build();
        return new ChatResponse(List.of(new Generation(a,finish)), metadata.build());
    }

    public static AssistantMessage request(String name, String args) {
        return AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("tool1", "function", name, args))).build();
    }

    public static AgentLoop loop(ChatModel model, GithubReader github) {
        return new AgentLoop(model, github, REDACT);
    }

    public static ChatModel twoTurns(AtomicInteger calls) {
        return prompt -> response(calls.incrementAndGet() == 1 ? request(SimilarIssues.NAME, ARGS)
                : new AssistantMessage(RESULT), 12);
    }
}
