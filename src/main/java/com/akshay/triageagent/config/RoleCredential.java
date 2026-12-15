package com.akshay.triageagent.config;

import java.util.function.Function;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.StringUtils;

enum RoleCredential {
    WEBHOOK(RuntimeRole.API, "github-webhook-secret", "GITHUB_WEBHOOK_SECRET", CredentialProperties::githubWebhookSecret),
    OAUTH_ID(RuntimeRole.API, "github-oauth-client-id", "GITHUB_OAUTH_CLIENT_ID", CredentialProperties::githubOauthClientId),
    OAUTH_SECRET(RuntimeRole.API, "github-oauth-client-secret", "GITHUB_OAUTH_CLIENT_SECRET", CredentialProperties::githubOauthClientSecret),
    GITHUB_READ(RuntimeRole.WORKER, "github-read-token", "GITHUB_READ_TOKEN", CredentialProperties::githubReadToken),
    GEMINI(RuntimeRole.WORKER, "gemini-api-key", "GEMINI_API_KEY", CredentialProperties::geminiApiKey),
    GITHUB_EXECUTION(RuntimeRole.EXECUTOR, "github-execution-token", "GITHUB_EXECUTION_TOKEN", CredentialProperties::githubExecutionToken);

    private final RuntimeRole owner;
    private final String property;
    private final String environmentVariable;
    private final Function<CredentialProperties, String> value;

    RoleCredential(RuntimeRole owner, String property, String environmentVariable,
                   Function<CredentialProperties, String> value) {
        this.owner = owner;
        this.property = property;
        this.environmentVariable = environmentVariable;
        this.value = value;
    }

    void requireOwnership(CredentialProperties credentials, ConfigurableEnvironment environment, RuntimeRole role) {
        boolean sharedRead = this == GITHUB_READ && role == RuntimeRole.API;
        if (role != owner && !sharedRead && (StringUtils.hasText(value.apply(credentials))
                || suppliedInProcessEnvironment(environment))) {
            throw new IllegalStateException("triage.credentials." + property + " is forbidden for the selected runtime role");
        }
    }

    void requireWebhookSecret(CredentialProperties credentials, ConfigurableEnvironment environment) {
        var raw = processValue(environment);
        if (!StringUtils.hasText(raw) || !raw.equals(value.apply(credentials))) {
            throw new IllegalStateException("API requires GITHUB_WEBHOOK_SECRET without a property override");
        }
    }

    void validateToken(CredentialProperties credentials, ConfigurableEnvironment environment) {
        String raw = processValue(environment);
        if (raw == null || !raw.matches("[A-Za-z0-9._~-]{1,512}") || !raw.equals(value.apply(credentials))) {
            throw new IllegalStateException(environmentVariable + " must be supplied without a property override");
        }
    }

    boolean suppliedInProcessEnvironment(ConfigurableEnvironment environment) {
        return StringUtils.hasText(processValue(environment));
    }

    private String processValue(ConfigurableEnvironment environment) {
        var source = environment.getPropertySources().get(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        return source != null && source.getProperty(environmentVariable) instanceof String rawValue
                ? rawValue : null;
    }
}
