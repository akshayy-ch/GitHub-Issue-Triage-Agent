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

    private static String decimal(java.math.BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String template(String part) {
        try {
            return new ClassPathResource("prompts/triage-" + part + "-v2.txt").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Missing prompt template");
        }
    }

    public static Prompts build(Issue issue, List<Label> labels, Redactor redactor, AgentProperties limits, Pricing pricing) {
        return build(issue,labels,redactor,limits,pricing,null,List.of(),null);
    }

    public static Prompts build(Issue issue,List<Label> labels,Redactor redactor,AgentProperties limits,
                                Pricing pricing,String sha,List<List<String>> groups,String repository) {
        List<String> allowed = labels.stream().map(Label::name)
                .filter(s -> !s.isBlank() && s.length() <= 50 && s.equals(redactor.data(s)) && s.indexOf(0) < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(s))
                .distinct().sorted().limit(100).toList();
        var data = new LinkedHashMap<String, Object>();
        data.put("revision",sha==null?"UNAVAILABLE":sha);
        data.put("issue", issue.number());
        data.put("title", SearchKeywords.clip(redactor.data(issue.title()), 512));
        data.put("body", SearchKeywords.clip(redactor.data(issue.body() == null ? "" : issue.body()), 8000));
        data.put("allowedLabels", allowed);
        String payload = Json.encode(data);
        String replay = SnapshotHash.digest("triage.replay.v3", SYSTEM, USER, payload, SnapshotHash.review(issue),
                pricing.model(), pricing.version(), pricing.categories(), decimal(pricing.usdPerMillion()),
                Boolean.toString(pricing.syntheticOnly()), decimal(limits.maxCostUsdPerRun()),
                Integer.toString(limits.maxInputTokens()), limits.runDeadline().toString(),
                Integer.toString(limits.maxModelTurns()), Integer.toString(limits.maxToolCalls()),
                Integer.toString(limits.maxToolBytes()), Integer.toString(limits.maxResultBytes()),
                "once-each-sequential-repair-once-v3","validate-v3","plain-text-v2",Json.encode(groups),
                repository==null?"UNAVAILABLE":repository,
                SearchCode.NAME,SearchCode.DESCRIPTION,SearchCode.SCHEMA,
                limits.promptVersion(), decimal(limits.temperature()), Integer.toString(limits.maxOutputTokens()),
                SimilarIssues.NAME, SimilarIssues.DESCRIPTION, SimilarIssues.SCHEMA);
        return new Prompts(SYSTEM, USER.formatted("untrusted-" + UUID.randomUUID(), payload), replay, Set.copyOf(allowed));
    }
}
