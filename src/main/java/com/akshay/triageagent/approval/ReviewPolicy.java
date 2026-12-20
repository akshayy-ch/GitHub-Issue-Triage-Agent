package com.akshay.triageagent.approval;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.agent.Redactor;
import com.akshay.triageagent.agent.SkipRules;
import com.akshay.triageagent.approval.Confirmations.Selection;
import com.akshay.triageagent.approval.ReviewStore.Proposal;
import com.akshay.triageagent.config.AgentProperties;
import com.akshay.triageagent.config.CredentialProperties;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.Issue;
import com.akshay.triageagent.github.GithubResponses.Label;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@Component
@Profile("api")
final class ReviewPolicy {
    private final GithubReader reader;
    private final AgentProperties limits;
    private final List<String> bots;
    private final List<List<String>> groups;
    private final Redactor redactor;
    private final DraftSanitizer sanitizer;

    ReviewPolicy(GithubReader reader, AgentProperties limits, Environment environment, CredentialProperties credentials) {
        this.reader = reader;
        this.limits = limits;
        var binder = Binder.get(environment);
        bots = binder.bind("triage.bot-logins", Bindable.listOf(String.class)).orElse(List.of());
        groups = binder.bind("triage.agent.exclusive-label-groups", Bindable.listOf(String.class)).orElse(List.of())
                .stream().map(g -> Arrays.stream(g.split(",")).map(String::strip).toList()).toList();
        redactor = new Redactor(credentials.githubReadToken(), credentials.githubWebhookSecret(),
                credentials.githubOauthClientSecret());
        sanitizer = new DraftSanitizer(reader.repository(), redactor::clean);
    }

    String repo() { return reader.repository().toLowerCase(Locale.ROOT); }
    String clean(String value) { return redactor.clean(value); }

    List<String> labels() {
        var all = reader.freshLabels().stream().map(Label::name).toList();
        return all.stream().filter(n -> !n.isBlank() && n.length() <= 50 && n.equals(clean(n))
                && !n.contains("<") && !n.contains(">") && n.indexOf(0) < 0
                && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(n))
                .distinct().sorted().limit(100)
                .filter(n -> n.equals(n.strip()) && !n.matches("(?s).*\\p{C}.*")
                        && all.stream().filter(n::equalsIgnoreCase).count() == 1).toList();
    }

    Issue current(Proposal p) {
        var issue = reader.getIssue(p.number());
        if (p.snapshot() == null || !Long.toString(issue.id()).equals(p.issueId()) || issue.number() != p.number()
                || !("https://github.com/" + repo() + "/issues/" + p.number()).equalsIgnoreCase(issue.url())) {
            throw ReviewStore.conflict();
        }
        return issue;
    }

    void eligible(Issue issue, Selection selection) {
        // Existing labels are additive context for review, even when ingestion would skip a new job.
        var withoutLabels = new Issue(issue.id(), issue.number(), issue.title(), issue.body(), issue.state(),
                issue.updatedAt(), issue.author(), issue.authorAssociation(), List.of(), issue.url());
        if (SkipRules.reason(withoutLabels, bots, limits.maintainerAssociations()) != null) throw ReviewStore.conflict();
        var existing = issue.labels().stream().map(Label::name).toList();
        if (selection.comment().isEmpty() && selection.labels().isEmpty()
                || selection.labels().stream().anyMatch(n -> existing.stream().anyMatch(n::equalsIgnoreCase))) {
            throw invalid();
        }
        exclusive(selection.labels(), existing);
    }

    private void exclusive(List<String> labels, List<String> existing) {
        exclusive(groups, labels, existing);
    }

    static void exclusive(List<List<String>> groups, List<String> labels, List<String> existing) {
        for (var group : groups) {
            if (labels.stream().anyMatch(n -> group.stream().anyMatch(n::equalsIgnoreCase))
                    && Stream.concat(labels.stream(), existing.stream())
                    .filter(n -> group.stream().anyMatch(n::equalsIgnoreCase)).count() > 1) throw invalid();
        }
    }

    Selection sanitize(Proposal p, List<String> allowed, List<String> labels, String comment) {
        if (labels.size() > 5 || labels.stream().distinct().count() != labels.size()
                || !allowed.containsAll(labels) || comment.length() > 2000) throw invalid();
        exclusive(labels, List.of());
        var refs = new References(p.sha(), Json.parse(p.evidence() == null ? "[]" : p.evidence(), 262144));
        var safe = sanitizer.sanitize(comment, refs);
        if (safe.length() > 2000 || !safe.equals(sanitizer.sanitize(safe, refs))) throw invalid();
        return new Selection(labels, safe);
    }

    String reason(String value) {
        if (value.isBlank() || value.length() > 500 || value.matches("(?s).*\\p{C}.*")
                || !value.equals(clean(value))) throw invalid();
        return value.strip();
    }

    static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }

    record References(String sha, JsonNode evidence) implements DraftSanitizer.References {
        public boolean issue(String number) {
            for (var e : evidence) {
                if ("ISSUE".equals(e.path("type").asString("")) && number.equals(e.path("ref").asString(""))) return true;
            }
            return false;
        }

        public boolean code(String path, String start, String end) {
            if (sha == null) return false;
            try {
                int first = start == null ? 0 : Integer.parseInt(start);
                int last = end == null ? first : Integer.parseInt(end);
                for (var e : evidence) {
                    if ("CODE".equals(e.path("type").asString("")) && sha.equals(e.path("commitSha").asString(""))
                            && path.equals(e.path("ref").asString(""))
                            && (start == null || first >= e.path("lineStart").asInt(Integer.MAX_VALUE)
                            && first <= last && last <= e.path("lineEnd").asInt(-1))) return true;
                }
            } catch (NumberFormatException ignored) { return false; }
            return false;
        }
    }
}
