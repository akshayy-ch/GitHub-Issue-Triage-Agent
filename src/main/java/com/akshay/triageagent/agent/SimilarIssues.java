package com.akshay.triageagent.agent;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.SearchKeywords;
import com.akshay.triageagent.queue.*;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import static com.akshay.triageagent.agent.RunLimit.Reason.*;

final class SimilarIssues implements ToolCallback {
    static final String NAME = "findSimilarIssues";
    static final String DESCRIPTION = "Search earlier issues using 3 to 8 literal words after cleaning. Avoid operators, qualifiers and punctuation. Supply boolean includeClosed and no extra keys. Returns at most 5.";
    static final String SCHEMA = """
            {"type":"object","properties":{"keywords":{"type":"string"},"includeClosed":{"type":"boolean"}},
             "required":["keywords","includeClosed"]}
            """;
    private final GithubReader github;
    private final Redactor redactor;

    SimilarIssues(GithubReader github, Redactor redactor) {
        this.github = github;
        this.redactor = redactor;
    }

    @Override public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder().name(NAME).description(DESCRIPTION).inputSchema(SCHEMA).build();
    }

    @Override public String call(String args) { throw new ModelOutputException(); }

    private record Hit(int number, String title, String state, String excerpt) {}

    String dispatch(RunContext run, ToolCall call) {
        return prepare(run,call).get();
    }

    java.util.function.Supplier<String> prepare(RunContext run, ToolCall call) {
        run.check();
        if (!NAME.equals(call.name()) || !"function".equals(call.type())) throw new ModelOutputException();
        var args = Json.parse(call.arguments(), 2048);
        Json.exact(args, "keywords", "includeClosed");
        String raw = Json.string(args.get("keywords"), 512);
        String keywords;
        try {
            keywords = SearchKeywords.clean(redactor.clean(raw));
        } catch (IllegalArgumentException ignored) {
            throw new ModelOutputException();
        }
        int words = keywords.split(" ").length;
        if (words < 3 || words > 8 || !args.get("includeClosed").isBoolean()) throw new ModelOutputException();
        boolean closed = args.get("includeClosed").asBoolean();
        return () -> execute(run,keywords,closed);
    }

    private String execute(RunContext run,String keywords,boolean closed) {
        if (run.remaining() < TimeUnit.SECONDS.toNanos(20)) throw run.stop(DEADLINE);
        int step = run.reserveTool();
        long start = System.nanoTime();
        String result = "{\"error\":\"search unavailable\"}";
        String error = null;
        var hits = new ArrayList<Hit>();
        var urls = new ArrayList<String>();
        try {
            run.check();
            var found = findSimilarIssues(keywords, closed);
            run.check();
            for (var item : found.hits()) {
                if (item.number() == run.job.issueNumber()) continue;
                var hit = new Hit(item.number(), SearchKeywords.clip(redactor.data(item.title()), 256),
                        SearchKeywords.clip(redactor.data(item.state()), 20),
                        item.excerpt() == null ? null : redactor.data(item.excerpt()));
                hits.add(hit);
                if (Json.bytes(Json.encode(Map.of("hits", hits))) > run.availableBytes()) {
                    hits.removeLast();
                    break;
                }
                // GithubReader constructs canonical URLs only after repository validation.
                urls.add(item.url());
                if (hits.size() == 5) break;
            }
            result = Json.encode(Map.of("hits", hits));
        } catch (RateLimitedException limited) {
            error = "RATE_LIMITED";
        } catch (RetryableException | FatalException unavailable) {
            if (unavailable instanceof RunLimit limit) throw limit;
            error = "SEARCH_FAILED";
        }
        run.check();
        run.addBytes(result);
        run.journal.tool(new RunJournal.Tool(step,NAME,
                Json.encode(Map.of("keywords", keywords, "includeClosed", closed)), result,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), error == null, error));
        run.check();
        if (error == null) {
            hits.forEach(hit -> run.evidence.add(hit.number()));
            run.issueUrls.addAll(urls);
        }
        return result;
    }

    private com.akshay.triageagent.github.GithubResponses.Search findSimilarIssues(String keywords, boolean includeClosed) {
        return github.searchIssues(keywords, includeClosed);
    }
}
