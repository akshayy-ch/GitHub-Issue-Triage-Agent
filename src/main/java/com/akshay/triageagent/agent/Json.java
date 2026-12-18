package com.akshay.triageagent.agent;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class Json {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private Json() {}

    public static String encode(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    static int bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    public static JsonNode parse(String value, int limit) {
        if (value == null) throw new ModelOutputException(ModelOutputException.Reason.ANSWER_JSON);
        if (value.length() > limit || bytes(value) > limit)
            throw new ModelOutputException(ModelOutputException.Reason.ANSWER_SIZE);
        try {
            return MAPPER.readTree(value);
        } catch (JacksonException ignored) {
            throw new ModelOutputException(ModelOutputException.Reason.ANSWER_JSON);
        }
    }

    static void exact(JsonNode node, String... fields) {
        if (node == null || !node.isObject() || !node.propertyNames().equals(Set.of(fields))) {
            throw new ModelOutputException();
        }
    }

    static String string(JsonNode node, int limit) {
        if (!node.isString()) throw new ModelOutputException();
        String value = node.asString();
        if (value.length() > limit || value.indexOf(0) >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new ModelOutputException();
        return value;
    }
}
