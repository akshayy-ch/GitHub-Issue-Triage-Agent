package com.akshay.triageagent;

import java.util.Map;
import java.util.UUID;

import com.akshay.triageagent.config.RuntimeRole;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

// Suite classes retain their own JUnit-managed container and timezone lifecycle.
public final class PostgresFixture {
    private PostgresFixture() {}

    public static String newDatabase(PostgreSQLContainer postgres) throws Exception {
        String name = "m0_" + UUID.randomUUID().toString().replace("-", "");
        // Create the fixture over the container's local socket before bootstrapping the host JVM application.
        var result = postgres.execInContainer("psql", "-X", "-w", "-v", "ON_ERROR_STOP=1",
                "-U", postgres.getUsername(), "-d", postgres.getDatabaseName(), "-c", "CREATE DATABASE " + name);
        assertThat(result.getExitCode()).as("create isolated PostgreSQL database").isZero();
        return postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/" + name);
    }

    public static SpringApplication application(PostgreSQLContainer postgres, String jdbcUrl, RuntimeRole role,
                                                String password, String webhookSecret) {
        return application(postgres, jdbcUrl, role, password, webhookSecret, Map.of());
    }

    public static SpringApplication application(PostgreSQLContainer postgres, String jdbcUrl, RuntimeRole role,
                                                String password, String webhookSecret, Map<String,Object> extra) {
        var application = new SpringApplication(TriageAgentApplication.class);
        var environment = new StandardEnvironment();
        var variables = new java.util.HashMap<String, Object>();
        variables.put("TRIAGE_WORKER_ENABLED", "false");
        variables.put("TRIAGE_OPERATIONS_PROBE", "false");
        variables.put("TRIAGE_OPERATIONS_EXPECTED_WORKERS","0");
        variables.putAll(extra);
        if (role != RuntimeRole.EXECUTOR) {
            variables.put("GITHUB_READ_TOKEN", "fixture-read");
        }
        if (role == RuntimeRole.API) {
            variables.putIfAbsent("GITHUB_OAUTH_CLIENT_ID", "fixture-id");
            variables.putIfAbsent("GITHUB_OAUTH_CLIENT_SECRET", "fixture-secret");
            variables.putIfAbsent("TRIAGE_REVIEWERS", "42");
            variables.putIfAbsent("TRIAGE_REVIEW_ORIGIN", "https://review.example.org");
        }
        if (webhookSecret != null) {
            variables.put("GITHUB_WEBHOOK_SECRET", webhookSecret);
        }
        String source = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(source, new SystemEnvironmentPropertySource(source, variables));
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);
        application.setDefaultProperties(Map.of(
                "spring.config.location", "classpath:/application.properties",
                "spring.main.banner-mode", "off",
                "triage.runtime.role", role.name(),
                "triage.github.repository.owner", "test-fixtures",
                "triage.github.repository.name", "triage-fixture",
                "spring.datasource.url", jdbcUrl,
                "spring.datasource.username", postgres.getUsername(),
                "spring.datasource.password", password,
                "server.address", "127.0.0.1",
                "server.port", 0
        ));
        return application;
    }
}
