package com.akshay.triageagent.webhook;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Profile;

@Profile("api")
@ConfigurationProperties("triage")
public record WebhookProperties(List<String> botLogins) {
    private static final Pattern LOGIN = Pattern.compile("[a-z0-9](?:[a-z0-9_-]{0,37}[a-z0-9])?(?:\\[bot])?");

    public WebhookProperties {
        botLogins = botLogins == null ? List.of() : botLogins.stream()
                .map(WebhookProperties::normalizeLogin).distinct().toList();
    }

    static String normalizeLogin(String login) {
        if (login == null || login.length() > 44 || !login.chars().allMatch(c -> c < 128)) {
            throw new IllegalArgumentException("Invalid GitHub login");
        }
        String normalized = login.toLowerCase(Locale.ROOT);
        if (!LOGIN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid GitHub login");
        }
        return normalized;
    }
}
