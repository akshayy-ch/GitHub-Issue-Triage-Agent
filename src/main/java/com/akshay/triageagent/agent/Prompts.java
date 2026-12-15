package com.akshay.triageagent.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.akshay.triageagent.config.AgentProperties;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.github.SearchKeywords;
import org.springframework.core.io.ClassPathResource;

public record Prompts(String system, String user, String replayHash, Set<String> allowed) {
    private static final String SYSTEM = template("system");
    private static final String USER = template("user");

    private static String template(String part) {
        try {
            return new ClassPathResource("prompts/triage-" + part + "-v1.txt").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Missing prompt template");
        }
    }

    public static Prompts build(Issue issue, List<Label> labels, Redactor redactor, AgentProperties limits, Pricing pricing) {
        List<String> allowed = labels.stream().map(Label::name)
                .filter(s -> !s.isBlank() && s.length() <= 50 && s.equals(redactor.clean(s)))
                .distinct().sorted().limit(100).toList();
        var data = new LinkedHashMap<String, Object>();
        data.put("issue", issue.number());
        data.put("title", redactor.data(SearchKeywords.clip(issue.title(), 512)));
        data.put("body", SearchKeywords.clip(redactor.data(issue.body() == null ? "" : issue.body()), 8000));
        data.put("allowedLabels", allowed.stream().map(redactor::data).toList());
        String payload = Json.encode(data);
        String replay = SnapshotHash.digest("triage.replay.v1", SYSTEM, USER, payload, SnapshotHash.review(issue),
                pricing.model(), Integer.toString(limits.maxModelTurns()), Integer.toString(limits.maxToolCalls()),
                Integer.toString(limits.maxToolBytes()), Integer.toString(limits.maxResultBytes()),
                "single-tool-then-json-v1",
                limits.promptVersion(), limits.temperature().toPlainString(), Integer.toString(limits.maxOutputTokens()),
                SimilarIssues.NAME, SimilarIssues.DESCRIPTION, SimilarIssues.SCHEMA);
        return new Prompts(SYSTEM, USER.formatted("untrusted-" + UUID.randomUUID(), payload), replay, Set.copyOf(allowed));
    }
}
