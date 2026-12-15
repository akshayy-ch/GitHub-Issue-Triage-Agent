package com.akshay.triageagent.github;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

import tools.jackson.databind.JsonNode;

public final class GithubResponses {
    private GithubResponses() {}

    public record Author(long id, String login, String type) {}
    public record Label(long id, String name, String color, String description) {}
    public record Issue(long id, int number, String title, String body, String state, Instant updatedAt,
                        Author author, String authorAssociation, List<Label> labels, String url) {}
    public record Comment(long id, String body, Author author, Instant updatedAt) {}
    public record Hit(long id, int number, String title, String state, String url, String excerpt, Instant updatedAt) {}
    public record Search(List<Hit> hits, boolean incomplete) {}

    static String text(JsonNode node, String key) {
        if (!node.path(key).isString()) throw new MalformedResponse();
        return node.path(key).asString();
    }

    static String nullable(JsonNode node, String key) {
        return node.path(key).isNull() ? null : text(node, key);
    }

    static long number(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) throw new MalformedResponse();
        return value.asLong();
    }

    static long id(JsonNode node) {
        long id = number(node, "id");
        if (id == 0) throw new MalformedResponse();
        return id;
    }

    static int issueNumber(JsonNode node) {
        long value = number(node, "number");
        if (value < 1 || value > Integer.MAX_VALUE) throw new MalformedResponse();
        return (int) value;
    }

    static Instant updated(JsonNode node) {
        try {
            return Instant.parse(text(node, "updated_at"));
        } catch (DateTimeParseException ignored) {
            throw new MalformedResponse();
        }
    }

    static Author author(JsonNode node) {
        var user = node.path("user");
        return user.isNull() ? null : new Author(id(user), text(user, "login"),
                user.has("type") ? text(user, "type") : null);
    }

    static Label label(JsonNode node) {
        return new Label(id(node), text(node, "name"), text(node, "color"), nullable(node, "description"));
    }

    static List<Label> labels(JsonNode array) {
        if (!array.isArray()) throw new MalformedResponse();
        return array.values().stream().map(GithubResponses::label).toList();
    }

    static Comment comment(JsonNode node) {
        return new Comment(id(node), text(node, "body"), author(node), updated(node));
    }
}
