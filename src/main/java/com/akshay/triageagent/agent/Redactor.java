package com.akshay.triageagent.agent;

import java.util.List;
import java.util.regex.Pattern;

public final class Redactor {
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?:gh[pousr]_|github_pat_|AIza|AQ\\.|sk-|Bearer\\s++)[A-Za-z0-9_./+=~-]++");
    private final List<String> configured;

    public Redactor(String... secrets) {
        configured = java.util.Arrays.stream(secrets).filter(s -> s != null && !s.isBlank())
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList();
    }

    public String clean(String input) {
        if (input == null) return null;
        for (String secret : configured) input = input.replace(secret, "[redacted]");
        return SECRET.matcher(input).replaceAll("[redacted]");
    }

    String data(String value) {
        return clean(value).replace("<", "&lt;").replace(">", "&gt;");
    }
}
