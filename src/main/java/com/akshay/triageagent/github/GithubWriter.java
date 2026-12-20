package com.akshay.triageagent.github;

import java.util.List;

import static com.akshay.triageagent.github.GithubResponses.*;

public final class GithubWriter {
    private final GithubHttp http;

    GithubWriter(GithubHttp http) {
        this.http = http;
    }

    public long accountId() { return id(http.get("/user")); }

    public Issue issue(int number) { return new GithubReader(http).getIssue(number); }

    public List<Label> repositoryLabels() { return new GithubReader(http).freshLabels(); }

    private record Labels(List<String> labels) {}
    private record Message(String body) {}

    public List<Comment> listComments(int number) {
        return http.pages(http.issue(number) + "/comments").stream().map(GithubResponses::comment).toList();
    }

    public List<Label> addLabels(int number, List<String> names) {
        if (names == null || names.isEmpty() || names.size() > 100
                || names.stream().anyMatch(n -> n == null || n.isBlank() || n.length() > 50)) {
            throw new IllegalArgumentException("Invalid labels");
        }
        return labels(http.post(http.issue(number) + "/labels", new Labels(List.copyOf(names))));
    }

    public Comment postComment(int number, String body) {
        if (body == null || body.isBlank() || body.length() > 65536) {
            throw new IllegalArgumentException("Invalid comment");
        }
        return comment(http.post(http.issue(number) + "/comments", new Message(body)));
    }

    public long checkQuota() {
        return http.checkQuota();
    }
}
