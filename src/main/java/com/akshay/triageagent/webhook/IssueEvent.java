package com.akshay.triageagent.webhook;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.regex.Pattern;

import com.akshay.triageagent.config.RepositoryProperties;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// Only project decision fields. The complete original JSON (including optional metadata) goes to JSONB.
record IssueEvent(String action, String repository, int number, Instant updatedAt, String sender) {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern ACTION = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
    private static final Pattern INSTANT = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})");

    static Optional<IssueEvent> parse(byte[] bytes) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode root = JSON.readTree(json);
            String action = text(root, "action");
            if (!ACTION.matcher(action).matches()) {
                throw new InvalidPayload();
            }
            if (!action.equals("opened") && !action.equals("reopened")) {
                return Optional.empty();
            }
            String repository = text(root.path("repository"), "full_name");
            JsonNode issue = root.path("issue");
            JsonNode number = issue.path("number");
            String timestamp = text(issue, "updated_at");
            if (!RepositoryProperties.validFullName(repository) || !number.isIntegralNumber()
                    || !number.canConvertToInt() || number.intValue() <= 0 || !INSTANT.matcher(timestamp).matches()) {
                throw new InvalidPayload();
            }
            OffsetDateTime updated = OffsetDateTime.parse(timestamp);
            if (updated.getYear() < 1) {
                throw new InvalidPayload();
            }
            String login = WebhookProperties.normalizeLogin(text(root.path("sender"), "login"));
            return Optional.of(new IssueEvent(action, repository, number.intValue(), updated.toInstant(), login));
        } catch (CharacterCodingException | JacksonException | DateTimeException | IllegalArgumentException ignored) {
            throw new InvalidPayload();
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject() || !node.path(field).isString()) {
            throw new InvalidPayload();
        }
        return node.path(field).asString();
    }

    static final class InvalidPayload extends RuntimeException {}
}
