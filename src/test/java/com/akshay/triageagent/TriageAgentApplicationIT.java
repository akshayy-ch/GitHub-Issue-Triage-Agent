package com.akshay.triageagent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.akshay.triageagent.config.CredentialProperties;
import com.akshay.triageagent.config.RuntimeProperties;
import com.akshay.triageagent.config.RuntimeRole;
import com.google.genai.Client;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@Isolated("Tests pause the shared PostgreSQL container and change the JVM default timezone")
@Execution(ExecutionMode.SAME_THREAD)
@ExtendWith(OutputCaptureExtension.class)
class TriageAgentApplicationIT {

    private static final String TEST_PASSWORD = UUID.randomUUID().toString();
    private static final String HISTORY_MISSING = "SELECT to_regclass('public.flyway_schema_history') IS NULL";
    private static final String RETRY_MESSAGE = "retrying within the startup deadline";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.16")
            .withDatabaseName("m0_fixture")
            .withUsername("m0_fixture")
            .withPassword(TEST_PASSWORD)
            .withEnv("POSTGRES_INITDB_ARGS", "--auth-host=scram-sha-256")
            .withReuse(false);

    private String jdbcUrl;
    private String previousTimeZoneProperty;
    private TimeZone previousTimeZone;

    @BeforeEach
    void createFreshDatabase() throws Exception {
        previousTimeZoneProperty = System.getProperty("user.timezone");
        previousTimeZone = TimeZone.getDefault();
        String name = "m0_" + UUID.randomUUID().toString().replace("-", "");
        // Create the fixture over the container's local socket before bootstrapping the host JVM application.
        var result = POSTGRES.execInContainer("psql", "-X", "-w", "-v", "ON_ERROR_STOP=1",
                "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName(), "-c", "CREATE DATABASE " + name);
        assertThat(result.getExitCode()).as("create isolated PostgreSQL database").isZero();
        jdbcUrl = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
    }

    @AfterEach
    void restoreJvmTimeZone() {
        TimeZone.setDefault(previousTimeZone);
        if (previousTimeZoneProperty == null) {
            System.clearProperty("user.timezone");
        } else {
            System.setProperty("user.timezone", previousTimeZoneProperty);
        }
    }

    @Test
    void contextLoads() throws Exception {
        // The original context-load assertion now exercises the production launcher and a real database.
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run("--spring.flyway.enabled=false");
             var http = newHttpClient()) {
            assertThat(context).isInstanceOf(ServletWebServerApplicationContext.class);
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBean(RuntimeProperties.class).role()).isEqualTo(RuntimeRole.API);
            assertThat(context.getBeansOfType(Flyway.class)).hasSize(1);
            assertThat(context.getBeansOfType(FlywayMigrationInitializer.class)).hasSize(1);
            try (var connection = context.getBean(DataSource.class).getConnection()) {
                assertThat(readValue(connection, "SELECT 1", Integer.class)).isEqualTo(1);
                assertThat(readValue(connection, "SHOW server_version_num", String.class)).isEqualTo("160016");
                assertThat(readValue(connection, HISTORY_MISSING, Boolean.class)).isFalse();
                assertThat(readValue(connection,
                        "SELECT count(*) FROM public.flyway_schema_history WHERE version IS NOT NULL",
                        Long.class)).isZero();
            }
            assertExternalClientsInactive(context);
            URI base = apiAddress(context);
            assertStatus(http, base, "/actuator/health", 200, "UP");
            assertStatus(http, base, "/actuator/health/liveness", 200, "UP");
            assertStatus(http, base, "/actuator/health/readiness", 200, "UP");
            for (String denied : new String[]{"/actuator/env", "/actuator/configprops",
                    "/actuator/health/postgres", "/unrelated"}) {
                assertThat(get(http, base, denied).statusCode()).as(denied).isEqualTo(403);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = RuntimeRole.class, names = {"WORKER", "EXECUTOR"})
    void nonWebRoleStartsWithoutRunningMigrations(RuntimeRole role) throws SQLException {
        try (var context = application(role, TEST_PASSWORD)
                .run("--spring.flyway.enabled=true", "--spring.main.web-application-type=servlet")) {
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBean(RuntimeProperties.class).role()).isEqualTo(role);
            assertThat(context).isNotInstanceOf(ServletWebServerApplicationContext.class);
            assertThat(context.getEnvironment().getProperty("local.server.port")).isNull();
            assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
            assertThat(context.getBeansOfType(FlywayMigrationInitializer.class)).isEmpty();
            try (var connection = context.getBean(DataSource.class).getConnection()) {
                assertThat(readValue(connection, "SELECT 1", Integer.class)).isEqualTo(1);
                assertThat(readValue(connection, HISTORY_MISSING, Boolean.class)).isTrue();
            }
            assertExternalClientsInactive(context);
            assertThat(context.getBean(CredentialProperties.class).githubExecutionToken()).isNullOrEmpty();
            assertThat(Arrays.stream(context.getBeanDefinitionNames()).noneMatch(name -> {
                        Class<?> type = context.getType(name, false);
                        return type != null && (type.getPackageName().startsWith("com.akshay.triageagent.github")
                                || type.getPackageName().startsWith("com.akshay.triageagent.execution"));
                    })).isTrue();
        }
    }

    @Test
    void databaseOutageAffectsReadinessAndRecoversInTheSameApiContext() throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run();
             var http = newHttpClient()) {
            URI base = apiAddress(context);
            assertStatus(http, base, "/actuator/health/readiness", 200, "UP");
            var containerId = POSTGRES.getContainerId();
            int port = POSTGRES.getMappedPort(5432);

            try (var outage = pausePostgres()) {
                assertStatus(http, base, "/actuator/health/liveness", 200, "UP");
                assertStatus(http, base, "/actuator/health/readiness", 503, "DOWN");
                assertStatus(http, base, "/actuator/health", 503, "DOWN");
                assertThat(context.isActive()).isTrue();
            }

            assertThat(POSTGRES.getContainerId()).isEqualTo(containerId);
            assertThat(POSTGRES.getMappedPort(5432)).isEqualTo(port);
            await("API readiness recovery", Duration.ofSeconds(20),
                    () -> get(http, base, "/actuator/health/readiness").statusCode() == 200);
            assertThat(apiAddress(context)).isEqualTo(base);
            assertStatus(http, base, "/actuator/health/readiness", 200, "UP");
            assertStatus(http, base, "/actuator/health", 200, "UP");
        }
    }

    @Test
    void actualAuthenticationFailureIsTerminalAndSanitized(CapturedOutput output) {
        String wrongPassword = "fixture-wrong-" + UUID.randomUUID();
        assertThatThrownBy(() -> application(RuntimeRole.WORKER, wrongPassword).run())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("PostgreSQL authentication failed ")
                .satisfies(failure -> assertThat(failure.getMessage())
                        .contains("phase=CONNECT", "sqlState=28P01", "exception=org.postgresql.util.PSQLException",
                                "retryable=false")
                        .doesNotContain(wrongPassword, TEST_PASSWORD, jdbcUrl, "password authentication failed for user"))
                .hasNoCause();
        assertThat(output.getAll()).doesNotContain(RETRY_MESSAGE, wrongPassword, TEST_PASSWORD, jdbcUrl,
                "password authentication failed for user");
    }

    @Test
    void stalledPostgresCannotExtendOverallStartupDeadline() throws Exception {
        try (var outage = pausePostgres()) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> application(RuntimeRole.EXECUTOR, TEST_PASSWORD).run(
                    "--triage.startup.database-timeout=3s", "--triage.startup.retry-interval=200ms"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Authenticated PostgreSQL readiness timed out").hasNoCause();
            assertThat(Duration.ofNanos(System.nanoTime() - started))
                    .isBetween(Duration.ofSeconds(3), Duration.ofSeconds(15));
        }
    }

    @Test
    void temporarilyUnavailableDatabaseAllowsTheWaitingWorkerToStart(CapturedOutput output) throws Exception {
        var launcher = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> result;
            try (var outage = pausePostgres()) {
                result = launcher.submit(() -> {
                    try (var context = application(RuntimeRole.WORKER, TEST_PASSWORD).run(
                            "--triage.startup.database-timeout=35s", "--triage.startup.retry-interval=250ms");
                         var connection = context.getBean(DataSource.class).getConnection()) {
                        return readValue(connection, "SELECT 1", Integer.class);
                    }
                });
                await("an actual failed JDBC attempt before PostgreSQL resumes", Duration.ofSeconds(15),
                        () -> output.getAll().contains(RETRY_MESSAGE) || result.isDone());
                assertThat(output.getAll()).contains(RETRY_MESSAGE);
                assertThat(result.isDone()).isFalse();
            }
            assertThat(result.get(40, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            launcher.shutdownNow();
        }
    }

    @Test
    void startsFromAsiaCalcuttaAndOpensRealUtcDatabaseSessions() throws SQLException {
        System.setProperty("user.timezone", "Asia/Calcutta");
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
        assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Calcutta");

        try (var context = application(RuntimeRole.WORKER, TEST_PASSWORD).run();
             var connection = context.getBean(DataSource.class).getConnection()) {
            assertThat(TimeZone.getDefault().getID()).isEqualTo("UTC");
            assertThat(readValue(connection, "SHOW TimeZone", String.class)).isEqualTo("UTC");
        }
    }

    private SpringApplication application(RuntimeRole role, String password) {
        var application = new SpringApplication(TriageAgentApplication.class);
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        application.setEnvironment(environment);
        application.setDefaultProperties(Map.of(
                "spring.config.location", "classpath:/application.properties",
                "spring.main.banner-mode", "off",
                "triage.runtime.role", role.name(),
                "triage.github.repository.owner", "test-fixtures",
                "triage.github.repository.name", "triage-fixture",
                "spring.datasource.url", jdbcUrl,
                "spring.datasource.username", POSTGRES.getUsername(),
                "spring.datasource.password", password,
                "server.address", "127.0.0.1",
                "server.port", 0
        ));
        return application;
    }

    private static void assertExternalClientsInactive(ConfigurableApplicationContext context) {
        assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
        assertThat(context.getBeansOfType(Client.class)).isEmpty();
        assertThat(context.getBeansOfType(ClientRegistrationRepository.class)).isEmpty();
        assertThat(context.getBeansOfType(ReactiveClientRegistrationRepository.class)).isEmpty();
    }

    private static <T> T readValue(Connection connection, String sql, Class<T> type) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getObject(1, type);
        }
    }

    private static AutoCloseable pausePostgres() {
        var client = DockerClientFactory.instance().client();
        var id = POSTGRES.getContainerId();
        client.pauseContainerCmd(id).exec();
        return () -> client.unpauseContainerCmd(id).exec();
    }

    private static void await(String description, Duration timeout, Callable<Boolean> condition) throws Exception {
        long started = System.nanoTime();
        while (System.nanoTime() - started < timeout.toNanos()) {
            if (condition.call()) {
                return;
            }
            Thread.sleep(Duration.ofMillis(100));
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    private static URI apiAddress(ConfigurableApplicationContext context) {
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        assertThat(port).isPositive();
        return URI.create("http://127.0.0.1:" + port);
    }

    private static HttpClient newHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static HttpResponse<String> get(HttpClient http, URI base, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(6)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(HttpClient http, URI base, String path, int statusCode, String status)
            throws Exception {
        var response = get(http, base, path);
        assertThat(response.statusCode()).as(path).isEqualTo(statusCode);
        var body = JSON.readTree(response.body());
        assertThat(body.path("status").asString()).isEqualTo(status);
        assertThat(body.has("details")).isFalse();
        assertThat(body.has("components")).isFalse();
    }
}
