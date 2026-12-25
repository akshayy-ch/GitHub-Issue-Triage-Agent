package com.akshay.triageagent.config;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.HashMap;
import java.util.stream.Stream;

import com.akshay.triageagent.TriageAgentApplication;
import com.google.genai.Client;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.env.MockPropertySource;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RuntimeRoleIsolationTests {

    private static final String MARKER = "synthetic-secret-marker";
    private static final String ROLE = "triage.runtime.role";
    private static final String CREDENTIALS = "triage.credentials.";
    private static final String DATABASE_PASSWORD = "spring.datasource.password";
    private static final Map<String, String> OWNERS = Map.of(
            "github-webhook-secret", "api",
            "github-oauth-client-id", "api",
            "github-oauth-client-secret", "api",
            "github-read-token", "worker",
            "gemini-api-key", "worker",
            "github-execution-token", "executor"
    );

    private final RuntimeRoleEnvironmentPostProcessor processor = new RuntimeRoleEnvironmentPostProcessor();

    @ParameterizedTest
    @CsvSource({"api, servlet, true", "worker, none, false", "executor, none, false"})
    void bootsWithRoleBoundariesInAnIsolatedContext(String role, String webType, boolean flywayEnabled) {
        var application = application(Map.of("TRIAGE_RUNTIME_ROLE", role));
        try (var context = application.run("--spring.main.web-application-type=" + (flywayEnabled ? "none" : "servlet"),
                "--spring.flyway.enabled=" + !flywayEnabled, "--spring.ai.model.chat=google-genai",
                "--spring.ai.model.embedding.text=google-genai", "--management.endpoint.env.access=unrestricted",
                "--management.endpoint.configprops.access=unrestricted", "--spring.profiles.active=local")) {
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("local", role);
            assertThat(context.getEnvironment().getProperty("spring.main.web-application-type")).isEqualTo(webType);
            assertThat(context.getEnvironment().getProperty("spring.flyway.enabled", Boolean.class)).isEqualTo(flywayEnabled);
            assertThat(context.getEnvironment().getProperty("spring.ai.model.chat")).isEqualTo("none");
            assertThat(context.getEnvironment().getProperty("management.endpoint.env.access")).isEqualTo("none");
            assertThat(context.getEnvironment().getProperty("management.endpoint.configprops.access")).isEqualTo("none");
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubReader.class))
                    .hasSize(role.equals("executor") ? 0 : 1);
            assertThat(context.containsBean("actionExecutor")).isFalse();
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubWriter.class)).isEmpty();
            assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
            assertThat(context.getBeansOfType(Client.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.agent.GeminiTransport.class)).isEmpty();
            assertThat(context.getBeansOfType(ClientRegistrationRepository.class))
                .hasSize(context.getEnvironment().matchesProfiles("api") ? 1 : 0);
            assertThat(context.getBeansOfType(ReactiveClientRegistrationRepository.class)).isEmpty();
            assertThat(context.getBeansOfType(Flyway.class)).isEmpty();

            if (flywayEnabled) {
                assertThat(context).isInstanceOf(ServletWebServerApplicationContext.class);
                assertThat(context.getBeansOfType(SecurityFilterChain.class)).isNotEmpty();
                assertThat(context.getBeansOfType(UserDetailsService.class)).isEmpty();
            } else {
                assertThat(context).isNotInstanceOf(ServletWebServerApplicationContext.class);
                assertThat(context.getBeansOfType(SecurityFilterChain.class)).isEmpty();
            }
        }
    }

    @Test
    void requiresRoleEvenWhenARoleProfileIsExplicitlyActive() {
        var environment = environment();
        environment.setActiveProfiles("api");
        assertRejected(environment, "triage.runtime.role must select exactly one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "unknown", "api,worker"})
    void rejectsInvalidRoleWithFixedDiagnostics(String value) {
        assertRejected(environment().withProperty(ROLE, value), "triage.runtime.role must select exactly one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "api,worker", "local,executor"})
    void rejectsConflictingExplicitProfiles(String profiles) {
        var environment = environment().withProperty(ROLE, "api");
        environment.setActiveProfiles(profiles.split(","));
        assertRejected(environment, "Active Spring role profiles must match triage.runtime.role");
    }

    @Test
    void acceptsMatchingAndNonRoleProfiles() {
        var environment = apiEnvironment();
        environment.setActiveProfiles("local", "api");
        process(environment);
        assertThat(environment.getActiveProfiles()).containsExactly("local", "api");
    }

    @Test
    void usesConfigDataAndCommandLinePrecedence(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("runtime.properties");
        Files.writeString(config, "triage.runtime.role=worker\n");
        String location = "--spring.config.additional-location=" + config.toUri();
        try (var context = application(Map.of("GEMINI_API_KEY", MARKER)).run(location)) {
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("worker");
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubReader.class))
                    .hasSize(1);
            assertThat(context.containsBean("actionExecutor")).isFalse();
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubWriter.class)).isEmpty();
            assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
            assertThat(context.getBeansOfType(Client.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.agent.GeminiTransport.class)).isEmpty();
        }
        try (var context = application(Map.of("TRIAGE_RUNTIME_ROLE", "worker", "GITHUB_READ_TOKEN", ""))
                .run(location, "--triage.runtime.role=executor")) {
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("executor");
        }
    }

    @Test
    void rejectsConflictingRoleFromConfigDataProfileGroup(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("runtime.properties");
        Files.writeString(config, "triage.runtime.role=api\nspring.profiles.group.local=worker\n");
        assertThatThrownBy(() -> application(Map.of()).run(
                "--spring.config.additional-location=" + config.toUri(), "--spring.profiles.active=local"))
                .hasMessage("Active Spring role profiles must match triage.runtime.role");
    }

    @ParameterizedTest
    @MethodSource("roleCredentials")
    void enforcesEveryRoleCredentialOwner(String role, String credential, String owner) {
        var environment = role.equals("api") ? apiEnvironment() : environment().withProperty(ROLE, role);
        environment.withProperty(CREDENTIALS + credential, MARKER);
        if (role.equals(owner) || (role.equals("api") && credential.equals("github-read-token"))) {
            if (credential.startsWith("github-oauth-")) {
                environment.withProperty(CREDENTIALS + "github-oauth-client-id", MARKER);
                environment.withProperty(CREDENTIALS + "github-oauth-client-secret", MARKER);
            }
            if (role.equals("worker")) {
                environment.withProperty(CREDENTIALS + "github-read-token", MARKER);
                environment.getPropertySources().addLast(systemEnvironment(Map.of("GITHUB_READ_TOKEN", MARKER)));
            } else if (credential.equals("github-execution-token")) {
                environment.getPropertySources().addLast(systemEnvironment(Map.of("GITHUB_EXECUTION_TOKEN", MARKER)));
            }
            process(environment);
            assertThat(environment.getActiveProfiles()).containsExactly(role);
        } else {
            assertRejected(environment, CREDENTIALS + credential + " is forbidden");
        }
    }

    @Test
    void rejectsCrossRoleEnvironmentSecretEvenWhenTheBoundPropertyIsShadowed() {
        var environment = environment().withProperty(ROLE, "api").withProperty(CREDENTIALS + "gemini-api-key", "");
        environment.getPropertySources().addLast(systemEnvironment(Map.of("GEMINI_API_KEY", MARKER)));
        assertRejected(environment, CREDENTIALS + "gemini-api-key is forbidden");
    }

    @Test
    void rejectsUnpairedOauthCredentialsWithoutPrintingValues() {
        assertRejected(environment().withProperty(ROLE, "api")
                .withProperty(CREDENTIALS + "github-oauth-client-secret", MARKER), "must be supplied together");
    }

    @ParameterizedTest
    @CsvSource({
            "spring.ai.google.genai.api-key, spring.ai.google.genai",
            "spring.ai.google.genai.embedding.api-key, spring.ai.google.genai",
            "spring.security.oauth2.client.registration.github.client-secret, spring.security.oauth2.client",
            "spring.security.oauth2.client.provider.github.issuer-uri, spring.security.oauth2.client"
    })
    void rejectsDirectFrameworkConfigurationForEveryRole(String key, String namespace) {
        for (String role : new String[]{"api", "worker", "executor"}) {
            assertRejected(environment().withProperty(ROLE, role).withProperty(key, MARKER),
                    namespace + " configuration is unavailable");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "SPRING_AI_GOOGLE_GENAI_API_KEY, spring.ai.google.genai",
            "SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_GITHUB_CLIENT_SECRET, spring.security.oauth2.client"
    })
    void rejectsDirectFrameworkEnvironmentVariables(String key, String namespace) {
        var environment = environment().withProperty(ROLE, "worker");
        environment.getPropertySources().addLast(systemEnvironment(Map.of(key, MARKER)));
        assertRejected(environment, namespace + " configuration is unavailable");
    }

    @Test
    void rejectsFrameworkCredentialsFromSpringApplicationJson() {
        String json = "{\"spring.ai.google.genai.api-key\":\"" + MARKER + "\"}";
        assertThatThrownBy(() -> application(Map.of("SPRING_APPLICATION_JSON", json))
                .run("--triage.runtime.role=worker"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("spring.ai.google.genai configuration is unavailable during M0")
                .satisfies(RuntimeRoleIsolationTests::assertNoCredentialInStackTrace);
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "username", "password"})
    void requiresExplicitDatabaseSettingsBeforeContextCreation(String field) {
        var environment = environment().withProperty(ROLE, "executor")
                .withProperty("spring.datasource." + field, " ");
        assertThatThrownBy(() -> process(environment)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spring.datasource." + field + " must be explicitly supplied")
                .satisfies(RuntimeRoleIsolationTests::assertNoCredentialInStackTrace);
    }

    private static Stream<Arguments> roleCredentials() {
        return Stream.of("api", "worker", "executor").flatMap(role -> OWNERS.entrySet().stream()
                .map(entry -> Arguments.of(role, entry.getKey(), entry.getValue())));
    }

    @Test
    void requiresActualApiWebhookSecretAndRejectsShadowing() {
        for (String value : new String[]{"", " ", MARKER}) {
            assertRejected(environment().withProperty(ROLE, "api")
                    .withProperty(CREDENTIALS + "github-webhook-secret", value), "GITHUB_WEBHOOK_SECRET");
        }
        assertRejected(apiEnvironment().withProperty(CREDENTIALS + "github-webhook-secret", "other"),
                "GITHUB_WEBHOOK_SECRET");
        for (String role : new String[]{"worker", "executor"}) {
            var env = environment().withProperty(ROLE, role).withProperty(CREDENTIALS + "github-webhook-secret", "");
            env.getPropertySources().addLast(systemEnvironment(Map.of("GITHUB_WEBHOOK_SECRET", MARKER)));
            assertRejected(env, "github-webhook-secret is forbidden");
        }
    }

    @Test
    void enabledExecutorStartsAndClosesWithoutReaderOrProvider() {
        var app = application(Map.of("TRIAGE_RUNTIME_ROLE","executor","GITHUB_EXECUTION_TOKEN",MARKER));
        app.addInitializers(c -> {
            var ctx = (GenericApplicationContext)c;
            ctx.registerBean(JdbcTemplate.class, () -> org.mockito.Mockito.mock(JdbcTemplate.class));
            ctx.registerBean(org.springframework.transaction.PlatformTransactionManager.class,
                    () -> org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
        });
        try (var context = app.run("--triage.executor.enabled=true","--triage.executor.account-id=42")) {
            assertThat(context.containsBean("actionExecutor")).isTrue();
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubReader.class)).isEmpty();
            assertThat(context.getBeansOfType(org.springframework.ai.chat.model.ChatModel.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubWriter.class)).hasSize(1);
        }
    }

    @Test
    void onlyProvisionedExecutorGetsWriter() {
        try (var context = application(Map.of("TRIAGE_RUNTIME_ROLE", "executor",
                "GITHUB_EXECUTION_TOKEN", MARKER)).run()) {
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubWriter.class)).hasSize(1);
            assertThat(context.getBeansOfType(com.akshay.triageagent.github.GithubReader.class)).isEmpty();
        }
    }

    @Test
    void rejectsMissingOrShadowedGitHubTokens() {
        assertRejected(environment().withProperty(ROLE, "worker"), "GITHUB_READ_TOKEN");
        assertRejected(apiEnvironment().withProperty(CREDENTIALS + "github-read-token", "other"), "GITHUB_READ_TOKEN");
        assertRejected(environment().withProperty(ROLE, "executor")
                .withProperty(CREDENTIALS + "github-execution-token", MARKER), "GITHUB_EXECUTION_TOKEN");
    }

    @Test
    void geminiRequiresExactBindingAndWorker() {
        for (String value : new String[]{"", "other"}) {
            var env = environment().withProperty(ROLE,"worker")
                    .withProperty("triage.worker.processor","gemini")
                    .withProperty(CREDENTIALS + "gemini-api-key",value);
            env.getPropertySources().addLast(systemEnvironment(Map.of("GEMINI_API_KEY",MARKER)));
            assertRejected(env,"GEMINI_API_KEY");
        }
        assertRejected(environment().withProperty(ROLE,"worker").withProperty("triage.worker.processor","gemini"),
                "GEMINI_API_KEY");
        assertRejected(apiEnvironment().withProperty("triage.worker.processor","gemini"),"active worker");
        assertRejected(environment().withProperty(ROLE,"executor").withProperty("triage.worker.processor","gemini"),
                "active worker");
    }

    @ParameterizedTest
    @ValueSource(strings={"GOOGLE_API_KEY","GOOGLE_GENAI_USE_VERTEXAI","GOOGLE_APPLICATION_CREDENTIALS",
            "GOOGLE_GEMINI_BASE_URL","GOOGLE_VERTEX_BASE_URL","GEMINI_API_ENDPOINT"})
    void alternateCredentialsRejected(String key) {
        var env=environment().withProperty(ROLE,"executor");
        env.getPropertySources().addLast(systemEnvironment(Map.of(key,MARKER)));
        assertRejected(env,"Alternate Google");
    }

    @Test
    void apiRequiresBothProcessBoundOAuthValues() {
        assertRejected(apiEnvironment().withProperty(CREDENTIALS + "github-oauth-client-id", "other"),
                "GITHUB_OAUTH_CLIENT_ID");
        assertRejected(apiEnvironment().withProperty(CREDENTIALS + "github-oauth-client-secret", "other"),
                "GITHUB_OAUTH_CLIENT_SECRET");
        var missing = apiEnvironment().withProperty(CREDENTIALS + "github-oauth-client-id", "")
                .withProperty(CREDENTIALS + "github-oauth-client-secret", "");
        missing.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                systemEnvironment(Map.of("GITHUB_WEBHOOK_SECRET", MARKER, "GITHUB_READ_TOKEN", MARKER)));
        assertRejected(missing, "GITHUB_OAUTH_CLIENT_ID");
    }

    private static MockEnvironment apiEnvironment() {
        var env = environment().withProperty(ROLE, "api").withProperty(CREDENTIALS + "github-webhook-secret", MARKER);
        env.withProperty(CREDENTIALS + "github-read-token", MARKER);
        env.withProperty(CREDENTIALS + "github-oauth-client-id", MARKER);
        env.withProperty(CREDENTIALS + "github-oauth-client-secret", MARKER);
        env.getPropertySources().addLast(systemEnvironment(Map.of("GITHUB_WEBHOOK_SECRET", MARKER,
                "GITHUB_OAUTH_CLIENT_ID", MARKER, "GITHUB_OAUTH_CLIENT_SECRET", MARKER,
                "GITHUB_READ_TOKEN", MARKER)));
        return env;
    }

    private static MockEnvironment environment() {
        return new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/triage")
                .withProperty("spring.datasource.username", "fixture-user")
                .withProperty(DATABASE_PASSWORD, MARKER);
    }

    public static SpringApplication application(Map<String, Object> variables) {
        var application = new SpringApplication(TriageAgentApplication.class);
        useTestProbe(application, budget -> SchemaRequirement.State.READY);
        var supplied = new HashMap<>(variables);
        supplied.put("TRIAGE_OPERATIONS_PROBE","false");
        if (!"executor".equals(supplied.get("TRIAGE_RUNTIME_ROLE"))) {
            supplied.putIfAbsent("GITHUB_READ_TOKEN", "fixture-read");
        }
        if ("api".equals(supplied.get("TRIAGE_RUNTIME_ROLE"))) {
            supplied.putIfAbsent("GITHUB_WEBHOOK_SECRET", MARKER);
            supplied.putIfAbsent("GITHUB_OAUTH_CLIENT_ID", "fixture-id");
            supplied.putIfAbsent("GITHUB_OAUTH_CLIENT_SECRET", "fixture-secret");
            supplied.putIfAbsent("TRIAGE_REVIEWERS", "42");
            supplied.putIfAbsent("TRIAGE_REVIEW_ORIGIN", "https://review.example.org");
            // This isolated role fixture excludes datasource auto-configuration.
            application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                    org.springframework.transaction.PlatformTransactionManager.class,
                    () -> org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class)));
            application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                    JdbcTemplate.class, () -> org.mockito.Mockito.mock(JdbcTemplate.class)));
        }
        var environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                systemEnvironment(supplied));
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                new MockPropertySource(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME));
        application.setEnvironment(environment);
        application.setDefaultProperties(Map.of(
                "triage.worker.enabled", "false",
                "spring.config.location", "classpath:/application.properties",
                "spring.autoconfigure.exclude", "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "spring.datasource.url", "jdbc:postgresql://localhost:5432/triage",
                "spring.datasource.username", "fixture-user",
                DATABASE_PASSWORD, MARKER,
                "triage.github.repository.owner", "sample-org",
                "triage.github.repository.name", "sandbox",
                "server.port", -1,
                "spring.main.banner-mode", "off"
        ));
        return application;
    }

    static void useTestProbe(SpringApplication application, StartupReadiness.Probe probe) {
        useTestInitializer(application, new DatabaseStartupInitializer((database, schema) -> probe));
    }

    static void useTestInitializer(SpringApplication application, DatabaseStartupInitializer initializer) {
        var initializers = new java.util.ArrayList<>(application.getInitializers());
        assertThat(initializers.stream().filter(DatabaseStartupInitializer.class::isInstance).count()).isEqualTo(1);
        initializers.removeIf(DatabaseStartupInitializer.class::isInstance);
        initializers.add(initializer);
        application.setInitializers(initializers);
    }

    private static SystemEnvironmentPropertySource systemEnvironment(Map<String, Object> variables) {
        return new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={-1,0,8080,65536})
    void rejectsUnsafeManagementPort(int port) {
        var env=apiEnvironment().withProperty("management.server.port",Integer.toString(port));
        assertThatThrownBy(() -> process(env)).hasMessageContaining("Separate management port required");
    }

    @org.junit.jupiter.api.Test
    void forbidsManagementPasswordInWorker() {
        assertThatThrownBy(()->application(Map.of("TRIAGE_RUNTIME_ROLE","worker",
                "TRIAGE_OPERATOR_PASSWORD",MARKER)).run()).hasMessageContaining("Operator authentication belongs")
                .satisfies(RuntimeRoleIsolationTests::assertNoCredentialInStackTrace);
    }

    private void process(MockEnvironment environment) {
        processor.postProcessEnvironment(environment, new SpringApplication(TriageAgentApplication.class));
    }

    private void assertRejected(MockEnvironment environment, String diagnostic) {
        assertThatThrownBy(() -> process(environment)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(diagnostic).satisfies(RuntimeRoleIsolationTests::assertNoCredentialInStackTrace);
    }

    private static void assertNoCredentialInStackTrace(Throwable failure) {
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString()).doesNotContain(MARKER);
    }
}
