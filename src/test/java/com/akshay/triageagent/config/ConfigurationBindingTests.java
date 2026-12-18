package com.akshay.triageagent.config;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigurationBindingTests {

    private static final String REDACTION_MARKER = "synthetic-redaction-marker";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> {
                var sources = context.getEnvironment().getPropertySources();
                sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                try {
                    sources.addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            })
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void bindsEnvironmentValuesAndAppliesGuideDefaults() {
        withEnvironment(Map.of(
                "TRIAGE_RUNTIME_ROLE", "worker",
                "TRIAGE_GITHUB_REPOSITORY_OWNER", "sample-org",
                "TRIAGE_GITHUB_REPOSITORY_NAME", "triage.sandbox",
                "TRIAGE_AGENT_MAXMODELTURNS", "5",
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://localhost:5432/triage",
                "SPRING_DATASOURCE_USERNAME", "fixture-user",
                "SPRING_DATASOURCE_PASSWORD", REDACTION_MARKER
        )).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(RuntimeProperties.class).role()).isEqualTo(RuntimeRole.WORKER);
            assertThat(context.getBean(RepositoryProperties.class).fullName()).isEqualTo("sample-org/triage.sandbox");
            assertThat(context.getBean(GeminiProperties.class).model()).isEqualTo("gemini-3.5-flash-lite");

            var agent = context.getBean(AgentProperties.class);
            assertThat(agent.maxModelTurns()).isEqualTo(5);
            assertThat(agent.maxToolCalls()).isEqualTo(10);
            assertThat(agent.runDeadline()).isEqualTo(Duration.ofSeconds(60));
            assertThat(agent.maxInputTokens()).isEqualTo(30_000);
            assertThat(agent.maxCostUsdPerRun()).isEqualByComparingTo("0.25");
            assertThat(agent.promptVersion()).isEqualTo("v3");

            var queue = context.getBean(QueueProperties.class);
            assertThat(queue.maxAttempts()).isEqualTo(4);
            assertThat(queue.leaseDuration()).isEqualTo(Duration.ofMinutes(5));
            assertThat(queue.heartbeatInterval()).isEqualTo(Duration.ofSeconds(30));

            var database = context.getBean(DataSourceProperties.class);
            DatabaseConfiguration.requireExplicitConnection(database);
            assertThat(database.getUrl()).isEqualTo("jdbc:postgresql://localhost:5432/triage");
            assertThat(database.getUsername()).isEqualTo("fixture-user");
            assertThat(database.getPassword()).isEqualTo(REDACTION_MARKER);
            assertThat(database.toString()).doesNotContain(REDACTION_MARKER);
        });
    }

    @ParameterizedTest
    @CsvSource({
            "triage.runtime.role=unknown, triage.runtime",
            "'triage.runtime.role=api,worker', triage.runtime",
            "triage.runtime.role=, role",
            "triage.github.repository.owner=, owner",
            "triage.github.repository.owner=https://github.com/example, owner",
            "triage.github.repository.name=../sample, name",
            "triage.github.repository.name=.., name",
            "triage.agent.max-model-turns=0, maxModelTurns",
            "triage.agent.max-input-tokens=999, maxInputTokens",
            "triage.agent.max-cost-usd-per-run=0.001, maxCostUsdPerRun",
            "triage.agent.run-deadline=-1s, runDeadline",
            "triage.queue.max-attempts=0, maxAttempts",
            "triage.queue.lease-duration=0s, leaseDuration",
            "triage.queue.heartbeat-interval=5m, heartbeat interval must be shorter"
    })
    void rejectsInvalidConfiguration(String setting, String diagnostic) {
        withRoleAndRepository().withPropertyValues(setting).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining(diagnostic);
        });
    }

    @Test
    void requiresRepositoryWhenNothingIsSuppliedForIt() {
        runner.withPropertyValues("triage.runtime.role=api").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("triage.github.repository");
        });
    }

    @ParameterizedTest
    @CsvSource({"api", "worker", "executor"})
    void doesNotRequireFutureCredentials(String role) {
        String webhook = role.equals("api") ? REDACTION_MARKER : "";
        withRoleAndRepository().withPropertyValues("triage.runtime.role=" + role,
                "GITHUB_WEBHOOK_SECRET=" + webhook).run(context -> {
            assertThat(context).hasNotFailed();
            var credentials = context.getBean(CredentialProperties.class);
            assertThat(credentials.githubWebhookSecret()).isEqualTo(webhook);
            assertThat(credentials.githubReadToken()).isEmpty();
            assertThat(credentials.githubExecutionToken()).isEmpty();
            assertThat(credentials.geminiApiKey()).isEmpty();
            assertThat(credentials.githubOauthClientId()).isEmpty();
            assertThat(credentials.githubOauthClientSecret()).isEmpty();
        });
    }

    @Test
    void mapsCredentialEnvironmentKeysWithoutDisplayingValues() {
        withEnvironment(Map.of(
                "GITHUB_WEBHOOK_SECRET", REDACTION_MARKER + "-webhook",
                "GITHUB_READ_TOKEN", REDACTION_MARKER + "-read",
                "GITHUB_EXECUTION_TOKEN", REDACTION_MARKER + "-execution",
                "GEMINI_API_KEY", REDACTION_MARKER + "-gemini",
                "GITHUB_OAUTH_CLIENT_ID", REDACTION_MARKER + "-oauth-id",
                "GITHUB_OAUTH_CLIENT_SECRET", REDACTION_MARKER + "-oauth-secret",
                "TRIAGE_GEMINI_MODEL", "gemini-fixture"
        )).withPropertyValues(
                "triage.runtime.role=api",
                "triage.github.repository.owner=sample-org",
                "triage.github.repository.name=sandbox"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            var credentials = context.getBean(CredentialProperties.class);
            assertThat(credentials.githubWebhookSecret()).isEqualTo(REDACTION_MARKER + "-webhook");
            assertThat(credentials.githubReadToken()).isEqualTo(REDACTION_MARKER + "-read");
            assertThat(credentials.githubExecutionToken()).isEqualTo(REDACTION_MARKER + "-execution");
            assertThat(credentials.geminiApiKey()).isEqualTo(REDACTION_MARKER + "-gemini");
            assertThat(credentials.githubOauthClientId()).isEqualTo(REDACTION_MARKER + "-oauth-id");
            assertThat(credentials.githubOauthClientSecret()).isEqualTo(REDACTION_MARKER + "-oauth-secret");
            assertThat(credentials.toString()).isEqualTo("CredentialProperties[redacted]");
            assertThat(context.getBean(GeminiProperties.class).model()).isEqualTo("gemini-fixture");
            assertThat(context.getEnvironment().getProperty("management.endpoint.env.access")).isEqualTo("none");
            assertThat(context.getEnvironment().getProperty("management.endpoint.configprops.access")).isEqualTo("none");
        });
    }

    @Test
    void incompleteOauthPairFailsWithoutIncludingCredentialValues() {
        withRoleAndRepository().withPropertyValues(
                "triage.credentials.github-oauth-client-secret=" + REDACTION_MARKER
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("GitHub OAuth client ID and client secret must be supplied together")
                    .satisfies(ConfigurationBindingTests::assertNoCredentialInStackTrace);
        });
    }

    @Test
    void missingDatabaseValuesFailWithPropertyNamesOnly() {
        withRoleAndRepository().run(context -> {
            var database = context.getBean(DataSourceProperties.class);
            assertThat(database.getUrl()).isNull();
            assertThat(database.getUsername()).isNull();
            assertThat(database.getPassword()).isNull();
            assertThatThrownBy(() -> DatabaseConfiguration.requireExplicitConnection(database))
                    .hasMessage("spring.datasource.url must be explicitly supplied");

            database.setUrl("jdbc:postgresql://localhost:5432/triage");
            database.setPassword(REDACTION_MARKER);
            assertThatThrownBy(() -> DatabaseConfiguration.requireExplicitConnection(database))
                    .hasMessage("spring.datasource.username must be explicitly supplied")
                    .satisfies(ConfigurationBindingTests::assertNoCredentialInStackTrace);

            database.setUsername("fixture-user");
            database.setPassword(" ");
            assertThatThrownBy(() -> DatabaseConfiguration.requireExplicitConnection(database))
                    .hasMessage("spring.datasource.password must be explicitly supplied");
        });
    }

    private static void assertNoCredentialInStackTrace(Throwable failure) {
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString()).doesNotContain(REDACTION_MARKER);
    }

    private ApplicationContextRunner withEnvironment(Map<String, Object> variables) {
        return runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables)));
    }

    private ApplicationContextRunner withRoleAndRepository() {
        return runner.withPropertyValues(
                "triage.runtime.role=api",
                "triage.github.repository.owner=sample-org",
                "triage.github.repository.name=sandbox"
        );
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties({
            RuntimeProperties.class, RepositoryProperties.class, GeminiProperties.class,
            AgentProperties.class, QueueProperties.class, CredentialProperties.class, DataSourceProperties.class
    })
    static class PropertiesConfiguration {
    }
}
