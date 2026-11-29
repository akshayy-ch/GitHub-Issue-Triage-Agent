package com.akshay.triageagent.config;

import jakarta.validation.constraints.AssertTrue;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.credentials")
public record CredentialProperties(
        String githubWebhookSecret,
        String githubReadToken,
        String githubExecutionToken,
        String geminiApiKey,
        String githubOauthClientId,
        String githubOauthClientSecret
) {
    @AssertTrue(message = "GitHub OAuth client ID and client secret must be supplied together")
    public boolean isGithubOauthPairComplete() {
        return StringUtils.hasText(githubOauthClientId) == StringUtils.hasText(githubOauthClientSecret);
    }

    @Override
    public String toString() {
        return "CredentialProperties[redacted]";
    }
}
