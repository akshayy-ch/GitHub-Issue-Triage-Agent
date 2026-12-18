package com.akshay.triageagent.github;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.akshay.triageagent.github.GithubResponses.*;

public final class GithubReader {
    private final GithubHttp http;
    private Instant expires = Instant.MIN;
    private List<Label> cached;

    GithubReader(GithubHttp http) {
        this.http = http;
    }

    public String repository() { return http.repo; }

    public String defaultRevision() {
        String base="/repos/"+http.repo;
        var metadata=http.get(base);
        if (!http.repo.equalsIgnoreCase(text(metadata,"full_name"))) throw new MalformedResponse();
        String branch=text(metadata,"default_branch");
        if (branch.length()>255 || !branch.matches("[a-zA-Z0-9._/-]+") || branch.contains("..")
                || branch.startsWith("/") || branch.endsWith("/") || branch.contains("//")
                || java.util.Arrays.asList(branch.split("/")).contains(".")) throw new MalformedResponse();
        var head=http.get(base+"/branches/{branch}",branch);
        if (!branch.equals(text(head,"name"))) throw new MalformedResponse();
        String sha=text(head.path("commit"),"sha");
        if (!sha.matches("[a-fA-F0-9]{40}")) throw new MalformedResponse();
        return sha.toLowerCase(java.util.Locale.ROOT);
    }

    public Issue getIssue(int number) {
        var node = http.get(http.issue(number));
        if (issueNumber(node) != number || node.has("pull_request")) throw new MalformedResponse();
        return new Issue(id(node), number, text(node, "title"), nullable(node, "body"), text(node, "state"),
                updated(node), author(node), text(node, "author_association"), labels(node.path("labels")), text(node, "html_url"));
    }

    public List<Label> freshLabels() {
        return http.pages("/repos/" + http.repo + "/labels").stream().map(GithubResponses::label).toList();
    }

    public synchronized List<Label> listLabels() {
        if (!http.clock.instant().isBefore(expires)) {
            cached = freshLabels();
            expires = http.clock.instant().plusSeconds(300);
        }
        return cached;
    }

    public Search searchIssues(String keywords, boolean includeClosed) {
        String query = SearchKeywords.clean(keywords) + " repo:" + http.repo + " is:issue"
                + (includeClosed ? "" : " state:open");
        var response = http.get("/search/issues?q={query}&per_page=100", query);
        var items = response.path("items");
        if (!items.isArray() || items.size() > 100 || !response.path("incomplete_results").isBoolean()) {
            throw new MalformedResponse();
        }
        var hits = new ArrayList<Hit>();
        for (var item : items) {
            if (item.has("pull_request") || !("https://api.github.com/repos/" + http.repo)
                    .equalsIgnoreCase(text(item, "repository_url"))) continue;
            String state = text(item, "state");
            if (!includeClosed && !"open".equals(state)) continue;
            int number = issueNumber(item);
            String url = "https://github.com/" + http.repo + "/issues/" + number;
            if (!url.equalsIgnoreCase(text(item, "html_url"))) continue;
            hits.add(new Hit(id(item), number, text(item, "title"), state, url,
                    SearchKeywords.clip(nullable(item, "body"), 300), updated(item)));
        }
        return new Search(List.copyOf(hits), response.path("incomplete_results").asBoolean()
                || number(response, "total_count") != hits.size());
    }

    public long checkQuota() {
        return http.checkQuota();
    }
}
