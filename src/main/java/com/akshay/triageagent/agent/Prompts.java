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

    private static final String COLLECT="\nCollection: optionally request one offered tool per turn, each once, or answer now.";
    private static final String FINAL="\nFinal answer only. No tools.";
    private static final String REPAIR="\nRepair: return fresh JSON only. No tools.";

    static String mode(boolean finalOnly,boolean repair) {
        return repair ? REPAIR : finalOnly ? FINAL : COLLECT;
    }

    static int modeBytes() {
        return Math.max(Json.bytes(COLLECT),Math.max(Json.bytes(FINAL),Json.bytes(REPAIR)));
    }

    static String repair(ModelOutputException.Reason reason) {
        return reason.guidance+" Return all eight fields. Without evidence use [], null duplicateOfIssue and human review.";
    }

    static List<String> contract() {
        var parts=new java.util.ArrayList<>(List.of(SYSTEM,USER,COLLECT,FINAL,REPAIR,
                "once-each-sequential-repair-once-v4","validate-v4","plain-text-v3",
                SearchCode.NAME,SearchCode.DESCRIPTION,SearchCode.SCHEMA,
                SimilarIssues.NAME,SimilarIssues.DESCRIPTION,SimilarIssues.SCHEMA));
        for (var reason : ModelOutputException.Reason.values()) parts.add(reason.name()+"="+repair(reason));
        return List.copyOf(parts);
    }

    static String replayHash(List<String> policy,String... inputs) {
        return SnapshotHash.digest("triage.replay.v4",Json.encode(policy),SnapshotHash.digest(inputs));
    }

    private static String decimal(java.math.BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String template(String part) {
        try {
            return new ClassPathResource("prompts/triage-" + part + "-v3.txt").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Missing prompt template");
        }
    }

    public static Prompts build(Issue issue, List<Label> labels, Redactor redactor, AgentProperties limits, Pricing pricing) {
        return build(issue,labels,redactor,limits,pricing,null,List.of(),null);
    }

    public static Prompts build(Issue issue,List<Label> labels,Redactor redactor,AgentProperties limits,
                                Pricing pricing,String sha,List<List<String>> groups,String repository) {
        if (!"v3".equals(limits.promptVersion())) throw new IllegalArgumentException("Unexpected prompt version");
        List<String> allowed = labels.stream().map(Label::name)
                .filter(s -> !s.isBlank() && s.length() <= 50 && s.equals(redactor.data(s)) && s.indexOf(0) < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(s))
                .distinct().sorted().limit(100).toList();
        var data = new LinkedHashMap<String, Object>();
        data.put("revision",sha==null?"UNAVAILABLE":sha);
        data.put("issue", issue.number());
        data.put("title", SearchKeywords.clip(redactor.data(issue.title()), 512));
        data.put("body", SearchKeywords.clip(redactor.data(issue.body() == null ? "" : issue.body()), 8000));
        data.put("allowedLabels", allowed);
        data.put("exclusiveGroups",groups.stream().map(group->allowed.stream()
                .filter(label->group.stream().anyMatch(label::equalsIgnoreCase)).toList())
                .filter(group->group.size()>1).distinct().toList());
        String payload = Json.encode(data);
        String replay = replayHash(contract(),payload, SnapshotHash.review(issue),
                pricing.model(), pricing.version(), pricing.categories(), decimal(pricing.usdPerMillion()),
                Boolean.toString(pricing.syntheticOnly()), decimal(limits.maxCostUsdPerRun()),
                Integer.toString(limits.maxInputTokens()), limits.runDeadline().toString(),
                Integer.toString(limits.maxModelTurns()), Integer.toString(limits.maxToolCalls()),
                Integer.toString(limits.maxToolBytes()), Integer.toString(limits.maxResultBytes()),
                Json.encode(groups),
                repository==null?"UNAVAILABLE":repository,
                limits.promptVersion(), decimal(limits.temperature()), Integer.toString(limits.maxOutputTokens()));
        return new Prompts(SYSTEM, USER.formatted("untrusted-" + UUID.randomUUID(), payload), replay, Set.copyOf(allowed));
    }
}
