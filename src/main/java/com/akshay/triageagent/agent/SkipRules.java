package com.akshay.triageagent.agent;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

import com.akshay.triageagent.config.AgentProperties.Maintainer;
import com.akshay.triageagent.github.GithubResponses.Issue;
import com.akshay.triageagent.github.MalformedResponse;

public final class SkipRules {
    private static final Set<String> ASSOCIATIONS = Set.of("NONE", "OWNER", "MEMBER", "COLLABORATOR",
            "CONTRIBUTOR", "FIRST_TIMER", "FIRST_TIME_CONTRIBUTOR", "MANNEQUIN");

    private SkipRules() {}

    public static String reason(Issue issue, Collection<String> bots, Set<Maintainer> maintainers) {
        if ("closed".equals(issue.state())) return "closed";
        var author = issue.author();
        if (!"open".equals(issue.state()) || author == null || author.type() == null || author.login() == null
                || !author.login().matches("(?i)[a-z0-9][a-z0-9_-]{0,38}(\\[bot])?")) {
            throw new MalformedResponse();
        }
        String login = author.login().toLowerCase(Locale.ROOT);
        if ("Bot".equalsIgnoreCase(author.type()) || login.endsWith("[bot]")
                || bots.stream().anyMatch(b -> login.equalsIgnoreCase(b.strip()))) return "bot_author";
        if (!"User".equalsIgnoreCase(author.type()) || issue.authorAssociation() == null) throw new MalformedResponse();
        String association = issue.authorAssociation().toUpperCase(Locale.ROOT);
        if (!ASSOCIATIONS.contains(association)) throw new MalformedResponse();
        if (maintainers.stream().anyMatch(m -> m.name().equals(association))) return "maintainer_author";
        if (!issue.labels().isEmpty()) return "already_labeled";
        String title = issue.title().strip();
        if (title.codePointCount(0, title.length()) < 5 && (issue.body() == null || issue.body().isBlank())) {
            return "empty_issue";
        }
        return null;
    }
}
