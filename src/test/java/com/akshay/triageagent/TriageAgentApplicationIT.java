package com.akshay.triageagent;

import java.math.BigDecimal;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.PGConnection;
import org.postgresql.util.PSQLException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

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
        jdbcUrl = PostgresFixture.newDatabase(POSTGRES);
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
                assertSuccessfulMigrations(jdbc(context));
                tableIdentity(jdbc(context));
                assertThat(context.getBean(Flyway.class).getConfiguration().isValidateOnMigrate()).isTrue();
            }
            assertExternalClientsInactive(context);
            assertThat(get(http, apiAddress(context), "/actuator/health").statusCode()).isEqualTo(403);
            assertThat(get(http, apiAddress(context), "/actuator/metrics").statusCode()).isEqualTo(403);
            URI base = managementAddress(context);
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
        List<Map<String, Object>> history;
        Map<String, Object> identity;
        try (var api = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            history = assertSuccessfulMigrations(jdbc(api));
            identity = tableIdentity(jdbc(api));
        }
        try (var context = application(role, TEST_PASSWORD)
                .run("--spring.flyway.enabled=true", "--spring.main.web-application-type=servlet")) {
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBean(RuntimeProperties.class).role()).isEqualTo(role);
            assertThat(context).isNotInstanceOf(ServletWebServerApplicationContext.class);
            assertThat(context.getEnvironment().getProperty("local.server.port")).isNull();
            assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
            assertThat(context.getBeansOfType(FlywayMigrationInitializer.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.webhook.WebhookController.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.webhook.EnqueueService.class)).isEmpty();
            assertThat(context.getBeansOfType(com.akshay.triageagent.webhook.HmacSignatureFilter.class)).isEmpty();
            try (var connection = context.getBean(DataSource.class).getConnection()) {
                assertThat(readValue(connection, "SELECT 1", Integer.class)).isEqualTo(1);
                assertThat(readValue(connection, HISTORY_MISSING, Boolean.class)).isFalse();
            }
            assertThat(assertSuccessfulMigrations(jdbc(context))).isEqualTo(history);
            assertThat(tableIdentity(jdbc(context))).isEqualTo(identity);
            assertExternalClientsInactive(context);
            assertThat(context.getBean(CredentialProperties.class).githubExecutionToken()).isNullOrEmpty();
            var integrationTypes = Arrays.stream(context.getBeanDefinitionNames())
                    .map(name -> context.getType(name, false))
                    .filter(type -> type != null && (type.getPackageName().startsWith("com.akshay.triageagent.github")
                            || type.getPackageName().startsWith("com.akshay.triageagent.execution")))
                    .map(Class::getName).toList();
            String configuration = "com.akshay.triageagent.github.GithubConfiguration";
            if (role == RuntimeRole.WORKER) {
                assertThat(integrationTypes).containsExactlyInAnyOrder(configuration,
                        com.akshay.triageagent.github.GithubReader.class.getName());
                assertThat(context.getBean(CredentialProperties.class).githubReadToken()).isEqualTo("fixture-read");
            } else {
                assertThat(integrationTypes).containsExactly(configuration);
                assertThat(context.getBean(CredentialProperties.class).githubReadToken()).isNullOrEmpty();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = RuntimeRole.class, names = {"WORKER", "EXECUTOR"})
    void emptyDatabaseTimesOutWithoutCreatingSchema(RuntimeRole role) {
        assertSchemaTimeout(role);
        assertUnmigrated(fixtureJdbc());
    }

    @ParameterizedTest
    @EnumSource(value = RuntimeRole.class, names = {"WORKER", "EXECUTOR"})
    void genuinePrefixRemainsUnchangedWhileRoleWaits(RuntimeRole role) {
        var jdbc = fixtureJdbc();
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).target("3").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(3);
        var history = jdbc.queryForList("SELECT * FROM public.flyway_schema_history ORDER BY installed_rank");
        assertThat(history).extracting(row -> row.get("version")).containsExactly("1", "2", "3");
        assertSchemaTimeout(role);
        assertThat(jdbc.queryForList("SELECT * FROM public.flyway_schema_history ORDER BY installed_rank"))
                .isEqualTo(history);
        assertThat(jdbc.queryForObject("""
                SELECT to_regclass('public.tool_invocations') IS NULL AND to_regclass('public.proposed_actions') IS NULL
                    AND to_regclass('public.action_executions') IS NULL
                """, Boolean.class)).isTrue();
    }

    @Test
    void emptyHistoryIsIncomplete(@TempDir Path emptyMigrations) {
        var jdbc = fixtureJdbc();
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("filesystem:" + emptyMigrations.toAbsolutePath()).load();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList("SELECT * FROM public.flyway_schema_history")).isEmpty();
        assertSchemaTimeout(RuntimeRole.EXECUTOR);
        assertThat(jdbc.queryForList("SELECT * FROM public.flyway_schema_history")).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = RuntimeRole.class, names = {"WORKER", "EXECUTOR"})
    void waitingRoleObservesApiMigrations(RuntimeRole role, CapturedOutput output) throws Exception {
        var launcher = Executors.newSingleThreadExecutor();
        try {
            var waiting = launcher.submit(() -> {
                try (var context = application(role, TEST_PASSWORD).run(
                        "--triage.startup.database-timeout=30s", "--triage.startup.retry-interval=150ms")) {
                    assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
                    return assertSuccessfulMigrations(jdbc(context));
                }
            });
            String signal = "Waiting for required database schema for " + role;
            await("authenticated schema wait", Duration.ofSeconds(10),
                    () -> output.getAll().contains(signal) || waiting.isDone());
            assertThat(output.getAll()).contains(signal);
            assertUnmigrated(fixtureJdbc());
            assertThat(waiting.isDone()).isFalse();
            try (var api = application(RuntimeRole.API, TEST_PASSWORD).run()) {
                assertThat(api.getBeansOfType(FlywayMigrationInitializer.class)).hasSize(1);
                var applied = assertSuccessfulMigrations(jdbc(api));
                assertThat(waiting.get(35, TimeUnit.SECONDS)).isEqualTo(applied);
                assertThat(output.getAll()).containsOnlyOnce("Required schema readiness verified for " + role);
            }
        } finally {
            launcher.shutdownNow();
            assertThat(launcher.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void schemaInspectionWorksWithReadOnlyTransactionsOutsidePublicSearchPath() throws SQLException {
        migrateThroughApi();
        var jdbc = fixtureJdbc();
        var history = assertSuccessfulMigrations(jdbc);
        var identity = tableIdentity(jdbc);
        try (var context = application(RuntimeRole.WORKER, TEST_PASSWORD).run(
                "--spring.datasource.url=" + jdbcUrl + "&currentSchema=pg_catalog&options=-c%20default_transaction_read_only=on",
                "--triage.startup.database-timeout=5s", "--triage.startup.retry-interval=100ms");
             var connection = context.getBean(DataSource.class).getConnection()) {
            assertThat(readValue(connection, "SHOW transaction_read_only", String.class)).isEqualTo("on");
            assertThat(readValue(connection, "SELECT current_schema()", String.class)).isEqualTo("pg_catalog");
        }
        assertThat(assertSuccessfulMigrations(jdbc)).isEqualTo(history);
        assertThat(tableIdentity(jdbc)).isEqualTo(identity);
    }

    @Test
    void historyPermissionDeniedIsTerminalAndSanitized(CapturedOutput output) {
        migrateThroughApi();
        // The fixture superuser can assume this built-in role, which has no history SELECT grant.
        assertThatThrownBy(() -> launchExpectingFailure(RuntimeRole.EXECUTOR,
                "--spring.datasource.url=" + jdbcUrl + "&options=-c%20role=pg_read_all_settings",
                "--triage.startup.database-timeout=10s"))
                .hasMessageContaining("phase=SCHEMA").hasMessageContaining("sqlState=42501")
                .hasMessageContaining("retryable=false").hasNoCause();
        assertThat(output.getAll()).doesNotContain("permission denied for table", RETRY_MESSAGE, TEST_PASSWORD);
    }

    // Corrupt only this invocation's disposable database. Never alter application migration resources.
    @ParameterizedTest(name = "incompatible schema fixture {index}")
    @ValueSource(strings = {
            "UPDATE public.flyway_schema_history SET success = false WHERE version = '4'",
            "DELETE FROM public.flyway_schema_history WHERE version = '3'",
            "UPDATE public.flyway_schema_history SET version = '2' WHERE version = '3'",
            "UPDATE public.flyway_schema_history SET script = 'fixture-untrusted-marker' WHERE version = '2'",
            "UPDATE public.flyway_schema_history SET installed_rank = 13 WHERE version = '2'",
            """
            INSERT INTO public.flyway_schema_history
                (installed_rank, version, description, type, script, installed_by, execution_time, success)
            VALUES (13, '13', 'future', 'SQL', 'V13__future.sql', 'fixture', 1, true)
            """,
            "DROP TABLE public.action_executions",
            "DROP TABLE public.model_invocations",
            "ALTER TABLE public.flyway_schema_history DROP COLUMN script",
            "ALTER TABLE public.flyway_schema_history ALTER COLUMN success TYPE text USING success::text",
            "ALTER TABLE public.flyway_schema_history RENAME TO original; CREATE VIEW public.flyway_schema_history AS SELECT * FROM public.original",
            "ALTER TABLE public.action_executions RENAME TO original; CREATE VIEW public.action_executions AS SELECT * FROM public.original"
    })
    void incompatibleSchemaFailsImmediately(String corruption, CapturedOutput output) {
        migrateThroughApi();
        fixtureJdbc().execute(corruption);
        long started = System.nanoTime();
        assertThatThrownBy(() -> launchExpectingFailure(RuntimeRole.WORKER, "--triage.startup.database-timeout=20s"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Required database schema is incompatible or has failed migrations").hasNoCause();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        assertThat(output.getAll()).doesNotContain("fixture-untrusted-marker", TEST_PASSWORD, RETRY_MESSAGE,
                "Waiting for required database schema");
    }

    private void migrateThroughApi() {
        try (var api = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            assertSuccessfulMigrations(jdbc(api));
        }
    }

    private JdbcTemplate fixtureJdbc() {
        // Some fixtures connect before any Boot context has established UTC.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        return new JdbcTemplate(new DriverManagerDataSource(jdbcUrl, POSTGRES.getUsername(), TEST_PASSWORD));
    }

    private static void assertUnmigrated(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject(HISTORY_MISSING, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT NOT EXISTS (SELECT 1 FROM pg_tables WHERE schemaname = 'public'
                    AND tablename IN ('webhook_deliveries', 'triage_jobs', 'triage_runs', 'tool_invocations',
                                      'proposed_actions', 'action_executions'))
                """, Boolean.class)).isTrue();
    }

    private void assertSchemaTimeout(RuntimeRole role) {
        long started = System.nanoTime();
        assertThatThrownBy(() -> launchExpectingFailure(role, "--spring.flyway.enabled=true",
                "--triage.startup.database-timeout=2s", "--triage.startup.retry-interval=150ms"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Required database schema readiness timed out").hasNoCause();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(12));
    }

    private void launchExpectingFailure(RuntimeRole role, String... args) {
        try (var ignored = application(role, TEST_PASSWORD).run(args)) {
            throw new AssertionError("Startup unexpectedly succeeded");
        }
    }

    @Test
    void databaseOutageAffectsReadinessAndRecoversInTheSameApiContext() throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run();
             var http = newHttpClient()) {
            URI base = managementAddress(context);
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
            assertThat(managementAddress(context)).isEqualTo(base);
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
                        .contains("phase=CONNECT", "sqlState=28P01", "exception=" + PSQLException.class.getName(),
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
        migrateThroughApi();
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
            assertThat(launcher.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void startsFromAsiaCalcuttaAndOpensRealUtcDatabaseSessions() throws SQLException {
        migrateThroughApi();
        System.setProperty("user.timezone", "Asia/Calcutta");
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
        assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Calcutta");

        try (var context = application(RuntimeRole.WORKER, TEST_PASSWORD).run();
             var connection = context.getBean(DataSource.class).getConnection()) {
            assertThat(TimeZone.getDefault().getID()).isEqualTo("UTC");
            assertThat(readValue(connection, "SHOW TimeZone", String.class)).isEqualTo("UTC");
        }
    }


    @Test
    void upgradesFromSevenAndRejectsInvalidAccounting() {
        var jdbc = fixtureJdbc();
        var source = jdbc.getDataSource();
        Flyway.configure().dataSource(source).target("7").load().migrate();
        UUID delivery = insertDelivery(jdbc, "ledger", "issues", "opened", 42);
        UUID job = jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, "e".repeat(64));
        UUID run = insertRun(jdbc, job, 1L);
        jdbc.update("""
                INSERT INTO model_invocations(run_id,turn,pricing_version,usd_per_million,reserved_input,
                    reserved_output,reserved_cost,accounted_cost,disposition)
                VALUES (?,1,'synthetic',1,1,1,1,1,'RESERVED')
                """, run);
        // PostgreSQL orders NaN above every finite numeric. Reproduce V7, then restore the fixture.
        assertThat(jdbc.update("UPDATE model_invocations SET usd_per_million='NaN', reserved_cost='NaN', accounted_cost='NaN'")).isOne();
        jdbc.update("UPDATE model_invocations SET usd_per_million=1,reserved_cost=1,accounted_cost=1");
        assertThat(Flyway.configure().dataSource(source).load().migrate().migrationsExecuted).isEqualTo(5);
        assertSuccessfulMigrations(jdbc);
        for (String column : List.of("usd_per_million", "reserved_cost", "accounted_cost")) {
            for (String value : List.of("NaN", "Infinity", "-Infinity", "0", "-1")) {
                rejected(() -> jdbc.update("UPDATE model_invocations SET " + column + "=?::numeric", value),
                        value.endsWith("Infinity") ? "22003" : "23514", null);
            }
        }
        rejected(() -> jdbc.update("UPDATE model_invocations SET accounted_cost=0.5"), "23514", null);
        rejected(() -> jdbc.update("UPDATE model_invocations SET disposition='OBSERVED'"), "23514", null);
        for (String value : List.of("null", "[]", "1", "true")) {
            rejected(() -> jdbc.update("UPDATE model_invocations SET usage_json=?::jsonb", value),
                    "23514", "ck_invocation_usage_object");
            rejected(() -> jdbc.update("UPDATE triage_runs SET snapshot_json=?::jsonb", value),
                    "23514", "ck_run_snapshot_object");
        }
        assertThat(jdbc.update("UPDATE model_invocations SET usage_json='{}',disposition='OBSERVED',accounted_cost=9000000000")).isOne();
        rejected(() -> jdbc.update("UPDATE model_invocations SET usage_json='null'"), "23514", null);
        assertThat(jdbc.update("""
                UPDATE triage_runs SET snapshot_json='{}',tokens_in=3000000000,estimated_cost_usd=9000000000
                 WHERE snapshot_json IS NULL
                """)).isOne();
    }

    @Test
    void upgradesFromSixWithoutInventingHistoricalUsage() {
        var jdbc = fixtureJdbc();
        Flyway.configure().dataSource(jdbc.getDataSource()).target("6").load().migrate();
        UUID delivery = insertDelivery(jdbc, "upgrade", "issues", "opened", 42);
        UUID job = jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, "c".repeat(64));
        UUID run = insertRun(jdbc, job, 1L);
        assertThat(Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate().migrationsExecuted).isEqualTo(6);
        assertSuccessfulMigrations(jdbc);
        assertThat(jdbc.queryForObject("SELECT snapshot_json IS NULL AND replay_hash IS NULL FROM triage_runs WHERE id=?",
                Boolean.class, run)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM model_invocations", Integer.class)).isZero();
        DatabaseCatalogAssertions.verifyTables(jdbc);
    }

    @Test
    void apiRestartRetainsMigrationHistoryAndTableIdentity() {
        Map<String, Object> tableIdentity;
        List<Map<String, Object>> history;
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            history = assertSuccessfulMigrations(jdbc);
            tableIdentity = tableIdentity(jdbc);
            assertThat(jdbc.queryForList("""
                    SELECT indexname FROM pg_indexes WHERE schemaname = 'public'
                        AND tablename IN ('webhook_deliveries', 'triage_jobs', 'triage_runs', 'tool_invocations',
                                            'proposed_actions', 'action_executions')
                    """, String.class)).contains("idx_deliveries_hash", "uq_active_job", "idx_jobs_due",
                    "idx_jobs_leases", "idx_jobs_delivery", "idx_runs_issue", "uq_runs_job_lease", "uq_invocations_run_step",
                    "uq_runs_id_job", "uq_proposals_run", "uq_live_proposal", "idx_proposals_status",
                    "idx_proposals_job", "uq_exec_key", "uq_exec_proposal_action", "idx_exec_due", "idx_exec_leases");
        }
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            assertThat(assertSuccessfulMigrations(jdbc)).isEqualTo(history);
            assertThat(tableIdentity(jdbc)).isEqualTo(tableIdentity);
        }
    }

    @Test
    void validatesChecksumAgainstAnIsolatedChangedCopy(@TempDir Path copies)
            throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var history = assertSuccessfulMigrations(jdbc(context));
            for (String name : new String[]{"V1__webhook_deliveries.sql", "V2__triage_jobs.sql",
                    "V3__triage_runs.sql", "V4__tool_invocations.sql",
                    "V5__proposed_actions.sql", "V6__action_executions.sql", "V7__model_invocations.sql", "V8__accounting_integrity.sql", "V9__issue_proposal_staging.sql", "V10__event_order_immutability.sql","V11__operational_accounting.sql","V12__operations_state.sql"}) {
                try (var resource = new ClassPathResource("db/migration/" + name).getInputStream()) {
                    Files.copy(resource, copies.resolve(name));
                }
            }
            Files.writeString(copies.resolve("V1__webhook_deliveries.sql"), "\n-- changed test copy\n",
                    StandardOpenOption.APPEND);
            var fixture = Flyway.configure().dataSource(context.getBean(DataSource.class))
                    .locations("filesystem:" + copies.toAbsolutePath()).load();
            var validation = fixture.validateWithResult();
            assertThat(validation.validationSuccessful).isFalse();
            assertThat(validation.invalidMigrations).singleElement().satisfies(invalid -> {
                assertThat(invalid.version).isEqualTo("1");
                assertThat(invalid.errorDetails.errorCode)
                        .isEqualTo(org.flywaydb.core.api.CoreErrorCode.CHECKSUM_MISMATCH);
            });
            assertThatThrownBy(fixture::migrate)
                    .isInstanceOf(FlywayValidateException.class);
            assertThat(assertSuccessfulMigrations(jdbc(context))).isEqualTo(history);
        }
    }

    @Test
    void installedCatalogAndPsqlExposeTheMigrationContract() throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            DatabaseCatalogAssertions.verifyTables(jdbc);
            DatabaseCatalogAssertions.verifyForeignKeys(jdbc);
            DatabaseCatalogAssertions.verifyIndexes(jdbc);

            String database = jdbc.queryForObject("SELECT current_database()", String.class);
            var describe = POSTGRES.execInContainer("psql", "-X", "-w", "-v", "ON_ERROR_STOP=1",
                    "-U", POSTGRES.getUsername(), "-d", database, "-c", "\\d triage_jobs");
            assertThat(describe.getExitCode()).as("psql job description").isZero();
            assertThat(describe.getStdout()).contains("triage_jobs_pkey", "uq_active_job", "idx_jobs_due",
                    "idx_jobs_leases", "idx_jobs_delivery");
        }
    }

    @Test
    void storesAndRetrievesOneReviewedIssueAcrossAllSixTables() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID delivery = insertDelivery(jdbc, "fixture-chain", "issues", "opened", 42);
            UUID job = jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, "c".repeat(64));
            long token = 3000000000L;
            // Synthetic row images only. No claim, authorization, approval or dispatch algorithm.
            jdbc.update("""
                    UPDATE triage_jobs SET status = 'PROCESSING', attempt_count = 1, lease_version = ?,
                        locked_by = 'fixture', locked_until = now() + interval '1 minute', last_heartbeat_at = now()
                    WHERE id = ?
                    """, token, job);
            UUID run = insertRun(jdbc, job, token);
            jdbc.update("""
                    UPDATE triage_runs SET issue_title = 'Fixture issue', issue_body = 'Synthetic body',
                        model_name = 'fixture-model', prompt_version = 'v1', commit_sha = repeat('a', 40),
                        estimated_cost_usd = 0.012345 WHERE id = ?
                    """, run);
            jdbc.update(INVOCATION_INSERT, run, 1, "second", true);
            jdbc.update(INVOCATION_INSERT, run, 0, "first", true);
            jdbc.update("""
                    UPDATE triage_runs SET status = 'AWAITING_APPROVAL', termination_reason = 'COMPLETED',
                        completed_at = now() WHERE id = ?
                    """, run);
            UUID proposal = insertProposal(jdbc, run, job, "PENDING_APPROVAL");
            jdbc.update("""
                    UPDATE triage_jobs SET status = 'SUCCEEDED', locked_by = NULL, locked_until = NULL,
                        last_heartbeat_at = NULL, updated_at = now() WHERE id = ?
                    """, job);
            jdbc.update("""
                    UPDATE proposed_actions SET revision = 2, approval_status = 'APPROVED',
                        reviewed_by_github_id = 4000000000, reviewed_by = 'fixture', reviewed_at = now(),
                        proposed_labels = ARRAY['draft'], final_labels = ARRAY['bug','review'],
                        draft_comment = 'draft', final_comment = 'reviewed', issue_snapshot_hash = repeat('a',64),
                        approved_manifest_hash = repeat('b',64), updated_at = now() WHERE id = ?
                    """, proposal);
            jdbc.update(EXEC_INSERT, proposal, "APPLY_LABELS", proposal + ":APPLY_LABELS",
                    "{\"labels\":[\"bug\",\"review\"]}");
            jdbc.update(EXEC_INSERT, proposal, "POST_COMMENT", proposal + ":POST_COMMENT",
                    "{\"comment\":\"reviewed\"}");

            // A failed parent delete must leave both the cascading children and protected history intact.
            rejected(() -> jdbc.update("DELETE FROM triage_runs WHERE id = ?", run), "23503", "fk_proposals_run_job");
            var rows = jdbc.queryForList("""
                    SELECT d.id AS delivery, j.id AS job, r.id AS run, p.id AS proposal, e.id AS execution,
                        r.lease_version, p.reviewed_by_github_id, r.estimated_cost_usd, e.action_type,
                        (SELECT string_agg(i.tool_name, ',' ORDER BY i.step_index)
                         FROM tool_invocations i WHERE i.run_id = r.id) AS tools,
                        CASE e.action_type WHEN 'APPLY_LABELS' THEN e.payload_json->'labels' = to_jsonb(p.final_labels)
                            ELSE e.payload_json->>'comment' = p.final_comment END AS matches_review
                    FROM webhook_deliveries d JOIN triage_jobs j ON j.delivery_id = d.id
                    JOIN triage_runs r ON r.job_id = j.id
                    JOIN proposed_actions p ON (p.run_id, p.job_id) = (r.id, j.id)
                    JOIN action_executions e ON e.proposal_id = p.id
                    WHERE d.delivery_id = 'fixture-chain' AND d.issue_number = r.issue_number
                        AND d.payload_json->>'fixture' = 'true' AND j.status = 'SUCCEEDED'
                        AND p.approval_status = 'APPROVED' AND r.completed_at >= r.started_at
                        AND p.reviewed_at >= p.created_at AND e.status = 'PENDING'
                    """);
            assertThat(rows).extracting(row -> row.get("action_type")).containsExactlyInAnyOrder("APPLY_LABELS", "POST_COMMENT");
            assertThat(rows).extracting(row -> row.get("execution")).doesNotHaveDuplicates().doesNotContainNull();
            assertThat(rows).allSatisfy(row -> assertThat(row).containsAllEntriesOf(Map.of(
                    "delivery", delivery, "job", job, "run", run, "proposal", proposal,
                    "lease_version", token, "reviewed_by_github_id", 4000000000L,
                    "estimated_cost_usd", new BigDecimal("0.012345"), "tools", "first,second", "matches_review", true)));
        }
    }

    @Test
    void constrainsDeliveriesAndPermitsNonIssueEvents() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID issue = insertDelivery(jdbc, "fixture-issue", "issues", "opened", 42);
            assertThat(issue).isNotNull();
            assertThat(jdbc.queryForObject("SELECT received_at IS NOT NULL FROM webhook_deliveries WHERE id = ?",
                    Boolean.class, issue)).isTrue();
            UUID nonIssue = insertDelivery(jdbc, "fixture-ping", "ping", null, null);
            assertThat(jdbc.queryForObject(
                    "SELECT issue_number IS NULL AND action IS NULL FROM webhook_deliveries WHERE id = ?",
                    Boolean.class, nonIssue)).isTrue();
            assertThat(insertDelivery(jdbc, "d".repeat(64), "reconcile", null, 42)).isNotNull();
            rejected(() -> insertDelivery(jdbc, "fixture-issue", "issues", "opened", 42),
                    "23505", "uq_webhook_deliveries_delivery_id");
            for (String column : new String[]{"delivery_id", "event_type", "repo_full_name", "payload_hash", "payload_json"}) {
                rejected(() -> jdbc.update("UPDATE webhook_deliveries SET " + column + " = NULL WHERE id = ?", issue),
                        "23502", null);
            }
            for (String[] field : new String[][]{{"delivery_id", "delivery_id"}, {"event_type", "event_type"},
                    {"repo_full_name", "repo"}}) {
                rejected(() -> jdbc.update("UPDATE webhook_deliveries SET " + field[0] + " = ? WHERE id = ?", " \t", issue),
                        "23514", "ck_deliveries_" + field[1] + "_nonblank");
            }
            for (String hash : new String[]{"a".repeat(63), "A".repeat(64), "g".repeat(64), "a".repeat(64) + " "}) {
                rejected(() -> jdbc.update("UPDATE webhook_deliveries SET payload_hash = ? WHERE id = ?", hash, issue),
                        "23514", "ck_deliveries_payload_hash");
            }
            for (int number : new int[]{0, -1}) {
                rejected(() -> jdbc.update("UPDATE webhook_deliveries SET issue_number = ? WHERE id = ?", number, issue),
                        "23514", "ck_deliveries_issue_positive");
            }
            rejected(() -> jdbc.update("UPDATE webhook_deliveries SET payload_json = 'null'::jsonb WHERE id = ?", issue),
                    "23514", "ck_deliveries_payload_not_json_null");
            rejected(() -> insertDelivery(jdbc, "d".repeat(65), "issues", "opened", 42), "22001", null);
        }
    }

    @Test
    void enforcesJobDefaultsForeignKeyRetryBudgetAndDigest() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID delivery = insertDelivery(jdbc, "fixture-job", "issues", "opened", 42);
            UUID job = jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, "a".repeat(64));
            assertThat(jdbc.queryForMap("""
                    SELECT status, attempt_count, max_attempts, lease_version FROM triage_jobs WHERE id = ?
                    """, job)).containsAllEntriesOf(Map.of(
                    "status", "PENDING", "attempt_count", 0, "max_attempts", 4, "lease_version", 0L));
            rejected(() -> jdbc.update(JOB_INSERT, UUID.randomUUID(), "b".repeat(64)), "23503", "fk_jobs_delivery");
            rejected(() -> jdbc.update("DELETE FROM webhook_deliveries WHERE id = ?", delivery), "23503", "fk_jobs_delivery");
            rejected(() -> jdbc.update("UPDATE triage_jobs SET issue_updated_at = NULL WHERE id = ?", job), "23502", null);
            rejected(() -> jdbc.update("UPDATE triage_jobs SET status = 'UNKNOWN' WHERE id = ?", job), "23514", "ck_jobs_status");
            for (String assignment : new String[]{"attempt_count = -1", "max_attempts = 0", "attempt_count = 5"}) {
                rejected(() -> jdbc.update("UPDATE triage_jobs SET " + assignment + " WHERE id = ?", job),
                        "23514", "ck_jobs_attempt_budget");
            }
            rejected(() -> jdbc.update("UPDATE triage_jobs SET lease_version = -1 WHERE id = ?", job),
                    "23514", "ck_jobs_lease_version");
            for (String badKey : new String[]{"f".repeat(63), "F".repeat(64), "g".repeat(64), "f".repeat(64) + " "}) {
                rejected(() -> jdbc.update(JOB_INSERT, delivery, badKey), "23514", "ck_jobs_idempotency_key");
            }
        }
    }

    @Test
    void enforcesLeaseShapeAndAllowsExpiredProcessingJobs() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID delivery = insertDelivery(jdbc, "fixture-lease", "issues", "opened", 42);
            UUID job = jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, "c".repeat(64));
            rejected(() -> jdbc.update("UPDATE triage_jobs SET status = 'PROCESSING' WHERE id = ?", job),
                    "23514", "ck_jobs_lease_ownership");
            assertThat(jdbc.update("""
                    UPDATE triage_jobs SET status = 'PROCESSING', locked_by = 'fixture-worker',
                        lease_version = 1, locked_until = now() - interval '1 minute', last_heartbeat_at = now()
                        WHERE id = ?
                    """, job)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT locked_until < now() FROM triage_jobs WHERE id = ?",
                    Boolean.class, job)).isTrue();
            for (String assignment : new String[]{"locked_by = NULL", "locked_by = '  '", "locked_until = NULL",
                    "last_heartbeat_at = NULL", "lease_version = 0", "status = 'SUCCEEDED'"}) {
                rejected(() -> jdbc.update("UPDATE triage_jobs SET " + assignment + " WHERE id = ?", job),
                        "23514", "ck_jobs_lease_ownership");
            }
            assertThat(jdbc.update("""
                    UPDATE triage_jobs SET status = 'RETRY_WAIT', locked_by = NULL, locked_until = NULL,
                        last_heartbeat_at = NULL WHERE id = ?
                    """, job)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT lease_version FROM triage_jobs WHERE id = ?", Long.class, job))
                    .isEqualTo(1L);
            for (String assignment : new String[]{"locked_by = 'fixture-worker'", "locked_until = now()",
                    "last_heartbeat_at = now()"}) {
                rejected(() -> jdbc.update("UPDATE triage_jobs SET " + assignment + " WHERE id = ?", job),
                        "23514", "ck_jobs_lease_ownership");
            }
        }
    }

    @Test
    void activeIndexRejectsAllActiveStatusPairsAndPermitsTerminalHistory() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID delivery = insertDelivery(jdbc, "fixture-index", "issues", "opened", 42);
            String[] active = {"PENDING", "PROCESSING", "RETRY_WAIT"};
            int identity = 0;
            for (String existing : active) {
                for (String incoming : active) {
                    String key = "%064x".formatted(++identity);
                    insertInStatus(jdbc, delivery, key, existing);
                    rejected(() -> insertInStatus(jdbc, delivery, key, incoming), "23505", "uq_active_job");
                }
            }
            String key = "f".repeat(64);
            for (String terminal : new String[]{"SUCCEEDED", "SKIPPED", "DEAD_LETTER"}) {
                insertInStatus(jdbc, delivery, key, terminal);
            }
            insertInStatus(jdbc, delivery, key, "PENDING");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM triage_jobs WHERE idempotency_key = ?", Long.class, key))
                    .isEqualTo(4L);
            assertThat(jdbc.queryForObject("""
                    SELECT count(DISTINCT idempotency_key) FROM triage_jobs
                    WHERE status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT')
                    """, Long.class)).isEqualTo(10L);

            String released = "a".repeat(64);
            insertInStatus(jdbc, delivery, released, "PENDING");
            rejected(() -> insertInStatus(jdbc, delivery, released, "PENDING"), "23505", "uq_active_job");
            assertThat(jdbc.update("UPDATE triage_jobs SET status = 'SUCCEEDED' WHERE idempotency_key = ?",
                    released)).isOne();
            insertInStatus(jdbc, delivery, released, "PENDING");
            assertThat(jdbc.queryForList("SELECT status FROM triage_jobs WHERE idempotency_key = ?", String.class,
                    released)).containsExactlyInAnyOrder("SUCCEEDED", "PENDING");
        }
    }

    @Test
    void concurrentActiveInsertsCannotBothCommit() throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            // Distinct deliveries exercise business-key uniqueness independently of external delivery identity.
            UUID firstDelivery = insertDelivery(jdbc, "fixture-race-first", "issues", "opened", 42);
            UUID secondDelivery = insertDelivery(jdbc, "fixture-race-second", "issues", "opened", 42);
            String key = "e".repeat(64);
            assertConcurrentConflict(context, JOB_INSERT, firstDelivery, secondDelivery, key, "uq_active_job");
            assertThat(jdbc.queryForList("SELECT delivery_id FROM triage_jobs WHERE idempotency_key = ?", UUID.class, key))
                    .containsExactly(firstDelivery);
        }
    }

    @Test
    void runDefaultsAndHistoricalClaimIdentity() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "historical", "a");
            UUID otherJob = insertRunFixtureJob(jdbc, "other-job", "b");
            long lease = (long) Integer.MAX_VALUE + 1;
            assertThat(jdbc.update("UPDATE triage_jobs SET lease_version = ? WHERE id = ?", lease, job)).isOne();
            UUID run = insertRun(jdbc, job, lease);
            assertThat(run).isNotNull();
            var defaults = jdbc.queryForMap("""
                    SELECT status, tokens_in, tokens_out, estimated_cost_usd, started_at, termination_reason,
                           latency_ms, completed_at, spring_boot_version, spring_ai_version
                    FROM triage_runs WHERE id = ?
                    """, run);
            assertThat(defaults).containsEntry("status", "RUNNING").containsEntry("tokens_in", 0L)
                    .containsEntry("tokens_out", 0L).containsEntry("estimated_cost_usd", new BigDecimal("0.000000"))
                    .containsEntry("termination_reason", null).containsEntry("latency_ms", null)
                    .containsEntry("completed_at", null).containsEntry("spring_boot_version", null)
                    .containsEntry("spring_ai_version", null);
            assertThat(defaults.get("started_at")).isNotNull();
            rejected(() -> insertRun(jdbc, UUID.randomUUID(), lease), "23503", "fk_runs_job");
            rejected(() -> insertRun(jdbc, job, lease), "23505", "uq_runs_job_lease");
            assertThat(jdbc.update("UPDATE triage_jobs SET lease_version = ? WHERE id = ?", lease + 1, job)).isOne();
            assertThat(insertRun(jdbc, job, lease + 1)).isNotEqualTo(run);
            assertThat(insertRun(jdbc, otherJob, lease)).isNotEqualTo(run);
            assertThat(jdbc.queryForObject("SELECT lease_version FROM triage_runs WHERE id = ?", Long.class, run))
                    .isEqualTo(lease);
            rejected(() -> jdbc.update("DELETE FROM triage_jobs WHERE id = ?", job), "23503", "fk_runs_job");
        }
    }

    @Test
    void runIntegrityAndFrameworkProvenance() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "run-integrity", "a");
            UUID run = insertRun(jdbc, job, 1);
            for (String status : List.of("RUNNING", "AWAITING_APPROVAL", "NEEDS_HUMAN", "COMPLETED",
                    "FAILED", "SUPERSEDED")) {
                assertThat(jdbc.update("UPDATE triage_runs SET status = ? WHERE id = ?", status, run)).isOne();
            }
            for (String reason : List.of("COMPLETED", "TOOL_CAP", "TURN_CAP", "DEADLINE", "BUDGET",
                    "LEASE_LOST", "MODEL_ERROR", "REPAIR_FALLBACK")) {
                assertThat(jdbc.update("UPDATE triage_runs SET termination_reason = ? WHERE id = ?", reason, run))
                        .isOne();
            }
            for (int value : new int[]{0, -1}) {
                rejected(() -> insertRun(jdbc, job, value), "23514", "ck_runs_lease_positive");
                rejected(() -> jdbc.update("UPDATE triage_runs SET issue_number = ? WHERE id = ?", value, run),
                        "23514", "ck_runs_issue_positive");
            }
            Map<String, String> invalidAssignments = Map.of(
                    "status = 'UNKNOWN'", "ck_runs_status",
                    "termination_reason = 'UNKNOWN'", "ck_runs_termination_reason",
                    "tokens_in = -1", "ck_runs_tokens_in_nonnegative",
                    "tokens_out = -1", "ck_runs_tokens_out_nonnegative",
                    "estimated_cost_usd = -0.000001", "ck_runs_cost_nonnegative_finite",
                    "estimated_cost_usd = 'NaN'::numeric", "ck_runs_cost_nonnegative_finite",
                    "latency_ms = -1", "ck_runs_latency_nonnegative",
                    "completed_at = started_at - interval '1 second'", "ck_runs_completion_order");
            invalidAssignments.forEach((assignment, constraint) ->
                    rejected(() -> jdbc.update("UPDATE triage_runs SET " + assignment + " WHERE id = ?", run),
                            "23514", constraint));
            // Constrained NUMERIC rejects infinities during conversion, before the named CHECK.
            for (String infinity : List.of("Infinity", "-Infinity")) {
                rejected(() -> jdbc.update("UPDATE triage_runs SET estimated_cost_usd = ?::numeric WHERE id = ?",
                        infinity, run), "22003", null);
            }

            assertThat(jdbc.update("UPDATE triage_runs SET completed_at = started_at WHERE id = ?", run)).isOne();
            assertThat(jdbc.update("""
                    UPDATE triage_runs SET completed_at = started_at + interval '1 second', latency_ms = 0,
                        spring_boot_version = '1.2.3-fixture', spring_ai_version = '4.5.6-fixture' WHERE id = ?
                    """, run)).isOne();
            assertThat(jdbc.queryForMap("SELECT spring_boot_version, spring_ai_version FROM triage_runs WHERE id = ?", run))
                    .containsExactlyInAnyOrderEntriesOf(Map.of(
                            "spring_boot_version", "1.2.3-fixture", "spring_ai_version", "4.5.6-fixture"));
            for (String blank : List.of("", " \t\n")) {
                rejected(() -> jdbc.update("UPDATE triage_runs SET spring_boot_version = ? WHERE id = ?", blank, run),
                        "23514", "ck_runs_spring_boot_version_nonblank");
                rejected(() -> jdbc.update("UPDATE triage_runs SET spring_ai_version = ? WHERE id = ?", blank, run),
                        "23514", "ck_runs_spring_ai_version_nonblank");
            }
        }
    }

    @Test
    void invocationDefaultsIntegrityJsonAndScopedCascade() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "invocation", "a");
            UUID run = insertRun(jdbc, job, 1);
            UUID otherRun = insertRun(jdbc, job, 2);
            UUID invocation = jdbc.queryForObject(INVOCATION_INSERT + " RETURNING id", UUID.class, run, 0, "fixture", true);
            assertThat(invocation).isNotNull();
            var defaults = jdbc.queryForMap("""
                    SELECT step_index, success, arguments_json, result_json, duration_ms, error_message, created_at
                    FROM tool_invocations WHERE id = ?
                    """, invocation);
            assertThat(defaults).containsEntry("step_index", 0).containsEntry("success", true)
                    .containsEntry("arguments_json", null).containsEntry("result_json", null)
                    .containsEntry("duration_ms", null).containsEntry("error_message", null);
            assertThat(defaults.get("created_at")).isNotNull();

            UUID failed = jdbc.queryForObject("""
                    INSERT INTO tool_invocations (run_id, step_index, tool_name, arguments_json, result_json,
                        duration_ms, success, error_message)
                    VALUES (?, 1, 'fixture', '{"query":{"limit":2}}', '{"items":[1,2]}', 0, false, 'Fixture failure')
                    RETURNING id
                    """, UUID.class, run);
            assertThat(jdbc.queryForMap("""
                    SELECT success, arguments_json #>> '{query,limit}' AS query_limit,
                        result_json -> 'items' ->> 1 AS item, error_message FROM tool_invocations WHERE id = ?
                    """, failed)).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "success", false, "query_limit", "2", "item", "2", "error_message", "Fixture failure"));
            assertThat(jdbc.update(INVOCATION_INSERT, otherRun, 0, "fixture", true)).isOne();
            rejected(() -> jdbc.update(INVOCATION_INSERT, UUID.randomUUID(), 0, "fixture", true),
                    "23503", "fk_invocations_run");
            rejected(() -> jdbc.update(INVOCATION_INSERT, run, 0, "fixture", true),
                    "23505", "uq_invocations_run_step");
            rejected(() -> jdbc.update(INVOCATION_INSERT, run, -1, "fixture", true),
                    "23514", "ck_invocations_step_nonnegative");
            for (String blank : List.of("", " \t\n")) {
                rejected(() -> jdbc.update(INVOCATION_INSERT, run, 2, blank, true),
                        "23514", "ck_invocations_tool_name_nonblank");
            }
            rejected(() -> jdbc.update("UPDATE tool_invocations SET duration_ms = -1 WHERE id = ?", invocation),
                    "23514", "ck_invocations_duration_nonnegative");
            rejected(() -> jdbc.update("""
                    INSERT INTO tool_invocations (run_id, step_index, tool_name) VALUES (?, 2, 'fixture')
                    """, run), "23502", null);
            assertThat(jdbc.update("DELETE FROM triage_runs WHERE id = ?", run)).isOne();
            assertThat(jdbc.queryForList("SELECT run_id FROM tool_invocations", UUID.class)).containsExactly(otherRun);
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"valid","mismatch","duplicate"})
    void upgradeEightWithProposals(String history) {
        var jdbc=fixtureJdbc();
        var source=jdbc.getDataSource();
        Flyway.configure().dataSource(source).target("8").load().migrate();
        UUID job=insertRunFixtureJob(jdbc,"legacy","a");
        UUID run=insertRun(jdbc,job,1);
        insertProposal(jdbc,run,job,"PENDING_APPROVAL");
        if (history.equals("mismatch")) jdbc.update("UPDATE triage_runs SET issue_number=43 WHERE id=?",run);
        if (history.equals("duplicate")) {
            UUID other=insertRunFixtureJob(jdbc,"second","b");
            insertProposal(jdbc,insertRun(jdbc,other,1),other,"PENDING_APPROVAL");
        }
        var flyway=Flyway.configure().dataSource(source).target("9").load();
        if (!history.equals("valid")) {
            assertThatThrownBy(flyway::migrate).isInstanceOf(org.flywaydb.core.api.FlywayException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM proposed_actions WHERE approval_status='PENDING_APPROVAL'",
                    Integer.class)).isEqualTo(history.equals("duplicate")?2:1);
            assertThat(jdbc.queryForObject("SELECT to_regclass('uq_pending_issue') IS NULL",Boolean.class)).isTrue();
            return;
        }
        assertThat(flyway.migrate().migrationsExecuted).isOne();
        assertThat(jdbc.queryForObject("""
            SELECT p.issue_number=42 AND p.repository_key=lower(d.repo_full_name)
                AND p.validation_notes IS NULL AND r.commit_sha IS NULL
            FROM proposed_actions p JOIN webhook_deliveries d ON d.id=p.delivery_id
            JOIN triage_runs r ON r.id=p.run_id
            """,Boolean.class)).isTrue();
        for (String statement : List.of("UPDATE proposed_actions SET repository_key='other/project'",
                "UPDATE proposed_actions SET issue_number=43","UPDATE triage_runs SET issue_number=43",
                "UPDATE webhook_deliveries SET repo_full_name='other/project'",
                "UPDATE webhook_deliveries SET issue_number=43")) {
            rejected(()->jdbc.update(statement),"23503",null);
        }
        UUID other=insertRunFixtureJob(jdbc,"another","b");
        rejected(()->jdbc.update("UPDATE triage_jobs SET delivery_id=(SELECT delivery_id FROM triage_jobs WHERE id=?) WHERE id=?",
                other,job),"23503",null);
        UUID second=insertRun(jdbc,other,1);
        rejected(()->jdbc.update("INSERT INTO proposed_actions(run_id,job_id,repository_key) VALUES (?,?,'other/repo')",
                second,other),"23503",null);
        rejected(()->insertProposal(jdbc,second,other,"PENDING_APPROVAL"),"23505","uq_pending_issue");
    }

    private static final String PROPOSAL_INSERT = "INSERT INTO proposed_actions (run_id, job_id) VALUES (?, ?)";

    @Test
    void proposalDefaultsAndAuditRelationships() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "proposal", "a");
            UUID other = insertRunFixtureJob(jdbc, "other", "b");
            UUID run = insertRun(jdbc, job, 1);
            rejected(() -> jdbc.update(PROPOSAL_INSERT, null, job), "23502", null);
            rejected(() -> jdbc.update(PROPOSAL_INSERT, run, null), "23502", null);
            rejected(() -> jdbc.update(PROPOSAL_INSERT, UUID.randomUUID(), job), "23503", "fk_proposals_run_job");
            rejected(() -> jdbc.update(PROPOSAL_INSERT, run, other), "23503", "fk_proposals_run_job");
            var row = jdbc.queryForMap(PROPOSAL_INSERT + " " + """
                    RETURNING id, revision, proposed_labels = '{}'::text[] AS empty_labels, approval_status,
                        needs_human_triage, created_at, updated_at, reviewed_by, reviewed_by_github_id, reviewed_at,
                        final_labels, final_comment, rejection_reason, issue_snapshot_hash, approved_manifest_hash
                    """, run, job);
            assertThat(row.get("id")).isInstanceOf(UUID.class);
            assertThat(row).containsEntry("revision", 1).containsEntry("empty_labels", true)
                    .containsEntry("approval_status", "PENDING_APPROVAL").containsEntry("needs_human_triage", false);
            assertThat(row.get("created_at")).isNotNull().isEqualTo(row.get("updated_at"));
            for (String field : List.of("reviewed_by", "reviewed_by_github_id", "reviewed_at", "final_labels",
                    "final_comment", "rejection_reason", "issue_snapshot_hash", "approved_manifest_hash")) {
                assertThat(row).containsEntry(field, null);
            }
            rejected(() -> insertProposal(jdbc, run, job, "REJECTED"), "23505", "uq_proposals_run");
            rejected(() -> jdbc.update("DELETE FROM triage_runs WHERE id = ?", run), "23503", "fk_proposals_run_job");
            // Both the run and the proposal reference the job. Either FK can block the delete first.
            rejected(() -> jdbc.update("DELETE FROM triage_jobs WHERE id = ?", job), "23503", null);
            assertThat(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT FROM pg_constraint WHERE conname = 'fk_proposals_job'
                        AND conrelid = 'proposed_actions'::regclass AND confrelid = 'triage_jobs'::regclass
                        AND contype = 'f' AND confdeltype = 'a')
                    """, Boolean.class)).isTrue();
        }
    }

    @Test
    void proposalReviewDataAndDigestDomains() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "review", "a");
            UUID id = insertProposal(jdbc, insertRun(jdbc, job, 1), job, "APPROVED");
            String snapshot = "ab12".repeat(16);
            String manifest = "cd34".repeat(16);
            jdbc.update("""
                    UPDATE proposed_actions SET proposed_labels = ARRAY['bug', 'area, ui'],
                        final_labels = ARRAY['reviewed'], draft_comment = 'draft', final_comment = 'final',
                        evidence_json = '{"refs":[{"issue":42}]}', validation_notes = '{"labels":{"removed":["bug"]}}',
                        reviewed_by = 'fixture', reviewed_by_github_id = 3000000000, reviewed_at = created_at,
                        duplicate_issue_number = 7, issue_snapshot_hash = ?, approved_manifest_hash = ? WHERE id = ?
                    """, snapshot, manifest, id);
            assertThat(jdbc.queryForMap("""
                    SELECT proposed_labels = ARRAY['bug', 'area, ui'] AS proposed,
                        final_labels = ARRAY['reviewed'] AS frozen, draft_comment, final_comment,
                        evidence_json #>> '{refs,0,issue}' AS issue, validation_notes #>> '{labels,removed,0}' AS removed,
                        reviewed_by, reviewed_by_github_id, issue_snapshot_hash, approved_manifest_hash
                    FROM proposed_actions WHERE id = ?
                    """, id)).containsAllEntriesOf(Map.of("proposed", true, "frozen", true, "draft_comment", "draft",
                    "final_comment", "final", "issue", "42", "removed", "bug", "reviewed_by", "fixture",
                    "reviewed_by_github_id", 3000000000L, "issue_snapshot_hash", snapshot, "approved_manifest_hash", manifest));
            for (String confidence : List.of("LOW", "MEDIUM", "HIGH")) {
                assertThat(jdbc.update("UPDATE proposed_actions SET confidence = ? WHERE id = ?", confidence, id)).isOne();
            }
            Map.of("revision = 0", "revision", "duplicate_issue_number = -1", "duplicate",
                    "reviewed_by_github_id = 0", "reviewer", "approval_status = 'INVALID'", "status",
                    "confidence = 'INVALID'", "confidence", "updated_at = created_at - interval '1s'", "update_order",
                    "reviewed_at = created_at - interval '1s'", "review_order").forEach((assignment, check) ->
                    rejected(() -> jdbc.update("UPDATE proposed_actions SET " + assignment + " WHERE id = ?", id),
                            "23514", "ck_proposals_" + check));
            for (String bad : List.of("a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64),
                    "a".repeat(63) + " ", snapshot + " ")) {
                rejected(() -> jdbc.update("UPDATE proposed_actions SET issue_snapshot_hash = ? WHERE id = ?", bad, id),
                        "23514", "ck_proposals_snapshot_hash");
                rejected(() -> jdbc.update("UPDATE proposed_actions SET approved_manifest_hash = ? WHERE id = ?", bad, id),
                        "23514", "ck_proposals_manifest_hash");
            }
        }
    }

    @Test
    void liveProposalsCompetePerJobAndPreserveHistoryForTheSameIssue() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            var live = List.of("PENDING_APPROVAL", "APPROVED");
            for (String existing : live) {
                UUID job = insertRunFixtureJob(jdbc, existing, existing.equals("APPROVED") ? "a" : "b");
                long lease = 0;
                for (String terminal : List.of("EXECUTED", "EXECUTION_FAILED", "REJECTED", "SUPERSEDED", "STALE")) {
                    insertProposal(jdbc, insertRun(jdbc, job, ++lease), job, terminal);
                }
                insertProposal(jdbc, insertRun(jdbc, job, ++lease), job, existing);
                for (String incoming : live) {
                    UUID run = insertRun(jdbc, job, ++lease);
                    rejected(() -> insertProposal(jdbc, run, job, incoming), "23505", "uq_live_proposal");
                }
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM proposed_actions", Long.class)).isEqualTo(12L);
            assertThat(jdbc.queryForObject("""
                    SELECT count(DISTINCT job_id) FROM proposed_actions
                    WHERE approval_status IN ('PENDING_APPROVAL', 'APPROVED')
                    """, Long.class)).isEqualTo(2L);
        }
    }

    @Test
    void concurrentLiveProposalsFromDifferentRunsCannotBothCommit() throws Exception {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "race", "a");
            UUID first = insertRun(jdbc, job, 1);
            UUID second = insertRun(jdbc, job, 2);
            assertConcurrentConflict(context, PROPOSAL_INSERT, first, second, job, "uq_live_proposal");
            assertThat(jdbc.queryForList("SELECT run_id FROM proposed_actions", UUID.class)).containsExactly(first);
        }
    }

    private static UUID insertProposal(JdbcTemplate jdbc, UUID run, UUID job, String status) {
        return jdbc.queryForObject("""
                INSERT INTO proposed_actions (run_id, job_id, approval_status) VALUES (?, ?, ?) RETURNING id
                """, UUID.class, run, job, status);
    }

    private static final String EXEC_INSERT = """
            INSERT INTO action_executions (proposal_id, action_type, execution_key, payload_json)
            VALUES (?, ?, ?, ?::jsonb)
            """;

    @Test
    void executionDefaultsPayloadAndIndependentUniqueKeys() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "actions", "a");
            // These synthetic rows exercise storage only. Approval authorization belongs to M7.
            UUID proposal = insertProposal(jdbc, insertRun(jdbc, job, 1), job, "EXECUTED");
            UUID other = insertProposal(jdbc, insertRun(jdbc, job, 2), job, "APPROVED");
            String key = proposal + ":APPLY_LABELS";
            var row = jdbc.queryForMap(EXEC_INSERT + """
                    RETURNING id, status, attempt_count, max_attempts, lease_version, created_at, updated_at,
                        next_run_at, locked_by, locked_until, last_heartbeat_at, external_ref, last_error, error_class,
                        payload_json #>> '{action,labels,1}' AS label, execution_key
                    """, proposal, "APPLY_LABELS", key, "{\"action\":{\"labels\":[\"bug\",\"review\"]}}");
            assertThat(row.get("id")).isInstanceOf(UUID.class);
            assertThat(row).containsEntry("status", "PENDING").containsEntry("attempt_count", 0)
                    .containsEntry("max_attempts", 4).containsEntry("lease_version", 0L)
                    .containsEntry("label", "review").containsEntry("execution_key", key);
            assertThat(row.get("created_at")).isNotNull().isEqualTo(row.get("updated_at")).isEqualTo(row.get("next_run_at"));
            for (String field : List.of("locked_by", "locked_until", "last_heartbeat_at", "external_ref",
                    "last_error", "error_class")) {
                assertThat(row).containsEntry(field, null);
            }
            rejected(() -> jdbc.update(EXEC_INSERT, other, "APPLY_LABELS", key, "{}"), "23505", "uq_exec_key");
            rejected(() -> jdbc.update(EXEC_INSERT, proposal, "APPLY_LABELS", "different", "{}"),
                    "23505", "uq_exec_proposal_action");
            rejected(() -> jdbc.update(EXEC_INSERT, UUID.randomUUID(), "POST_COMMENT", "missing", "{}"),
                    "23503", "fk_exec_proposal");
            rejected(() -> jdbc.update(EXEC_INSERT, null, "POST_COMMENT", "missing", "{}"), "23502", null);
            rejected(() -> jdbc.update(EXEC_INSERT, proposal, "INVALID", "invalid", "{}"), "23514", "ck_exec_action_type");
            for (String blank : List.of("", " \t\n")) {
                rejected(() -> jdbc.update(EXEC_INSERT, proposal, "POST_COMMENT", blank, "{}"),
                        "23514", "ck_exec_key_nonblank");
            }
            String comment = proposal + ":POST_COMMENT";
            rejected(() -> jdbc.update(EXEC_INSERT, proposal, "POST_COMMENT", comment, null), "23502", null);
            rejected(() -> jdbc.update(EXEC_INSERT, proposal, "POST_COMMENT", comment, "null"),
                    "23514", "ck_exec_payload_not_json_null");
            assertThat(jdbc.update(EXEC_INSERT, proposal, "POST_COMMENT", comment, "{}")).isOne();
            assertThat(jdbc.update(EXEC_INSERT, other, "APPLY_LABELS", other + ":APPLY_LABELS", "{}")).isOne();
            rejected(() -> jdbc.update("DELETE FROM proposed_actions WHERE id = ?", proposal),
                    "23503", "fk_exec_proposal");
        }
    }

    @Test
    void executionBudgetAndOwnershipAllowExpiredClaimsAndIndependentFencing() {
        try (var context = application(RuntimeRole.API, TEST_PASSWORD).run()) {
            var jdbc = jdbc(context);
            UUID job = insertRunFixtureJob(jdbc, "fencing", "a");
            UUID proposal = insertProposal(jdbc, insertRun(jdbc, job, 1), job, "APPROVED");
            UUID id = jdbc.queryForObject(EXEC_INSERT + " RETURNING id", UUID.class,
                    proposal, "POST_COMMENT", proposal + ":POST_COMMENT", "{}");
            Map.of("attempt_count = -1", "attempt_budget", "max_attempts = 0", "attempt_budget",
                    "attempt_count = 5", "attempt_budget", "lease_version = -1", "lease_version",
                    "updated_at = created_at - interval '1s'", "update_order", "status = 'STALE'", "status",
                    "status = 'SKIPPED'", "status", "status = 'PROCESSING'", "lease_ownership")
                    .forEach((assignment, check) -> rejectExecutionUpdate(jdbc, id, assignment, check));
            assertThat(jdbc.update("""
                    UPDATE action_executions SET status = 'PROCESSING', attempt_count = max_attempts,
                        lease_version = 3000000000, locked_by = 'fixture', locked_until = now() - interval '1s',
                        last_heartbeat_at = now() - interval '2s' WHERE id = ?
                    """, id)).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT lease_version FROM action_executions WHERE id = ? AND locked_until < now()
                    """, Long.class, id)).isEqualTo(3000000000L);
            for (String change : List.of("lease_version = 0", "locked_by = NULL", "locked_by = '  '",
                    "locked_until = NULL", "last_heartbeat_at = NULL", "status = 'SUCCEEDED'")) {
                rejectExecutionUpdate(jdbc, id, change, "lease_ownership");
            }
            for (String status : List.of("PENDING", "RETRY_WAIT", "SUCCEEDED", "DEAD_LETTER")) {
                assertThat(jdbc.update("""
                        UPDATE action_executions SET status = ?, locked_by = NULL, locked_until = NULL,
                            last_heartbeat_at = NULL WHERE id = ?
                        """, status, id)).isOne();
                for (String change : List.of("locked_by = 'fixture'", "locked_until = now()", "last_heartbeat_at = now()")) {
                    rejectExecutionUpdate(jdbc, id, change, "lease_ownership");
                }
            }
        }
    }

    private static void rejectExecutionUpdate(JdbcTemplate jdbc, UUID id, String assignment, String check) {
        rejected(() -> jdbc.update("UPDATE action_executions SET " + assignment + " WHERE id = ?", id),
                "23514", "ck_exec_" + check);
    }

    private static final String INVOCATION_INSERT = """
            INSERT INTO tool_invocations (run_id, step_index, tool_name, success) VALUES (?, ?, ?, ?)
            """;

    private static UUID insertRunFixtureJob(JdbcTemplate jdbc, String fixture, String digestCharacter) {
        UUID delivery = insertDelivery(jdbc, fixture, "issues", "opened", 42);
        return jdbc.queryForObject(JOB_INSERT + " RETURNING id", UUID.class, delivery, digestCharacter.repeat(64));
    }

    private static UUID insertRun(JdbcTemplate jdbc, UUID job, long lease) {
        return jdbc.queryForObject("""
                INSERT INTO triage_runs (job_id, lease_version, issue_number, issue_title)
                VALUES (?, ?, 42, '') RETURNING id
                """, UUID.class, job, lease);
    }

    private static final String JOB_INSERT = """
            INSERT INTO triage_jobs (delivery_id, idempotency_key, issue_updated_at)
            VALUES (?, ?, TIMESTAMPTZ '2026-01-01 00:00:00+00')
            """;

    private static JdbcTemplate jdbc(ConfigurableApplicationContext context) {
        return context.getBean(JdbcTemplate.class);
    }

    private static List<Map<String, Object>> assertSuccessfulMigrations(JdbcTemplate jdbc) {
        var history = jdbc.queryForList("""
                SELECT installed_rank, version, script, checksum, installed_on, success FROM flyway_schema_history
                    WHERE version IS NOT NULL ORDER BY installed_rank
                """);
        assertThat(history).satisfiesExactly(
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "1", "script", "V1__webhook_deliveries.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "2", "script", "V2__triage_jobs.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "3", "script", "V3__triage_runs.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "4", "script", "V4__tool_invocations.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "5", "script", "V5__proposed_actions.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "6", "script", "V6__action_executions.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "7", "script", "V7__model_invocations.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "8", "script", "V8__accounting_integrity.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "9", "script", "V9__issue_proposal_staging.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "10", "script", "V10__event_order_immutability.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "11", "script", "V11__operational_accounting.sql", "success", true)),
                row -> assertThat(row).containsAllEntriesOf(Map.of(
                        "version", "12", "script", "V12__operations_state.sql", "success", true)));
        return history;
    }

    private static Map<String, Object> tableIdentity(JdbcTemplate jdbc) {
        var identity = jdbc.queryForMap("""
                SELECT to_regclass('public.webhook_deliveries')::oid AS deliveries,
                       to_regclass('public.triage_jobs')::oid AS jobs,
                       to_regclass('public.triage_runs')::oid AS runs,
                       to_regclass('public.tool_invocations')::oid AS invocations,
                       to_regclass('public.proposed_actions')::oid AS proposals,
                       to_regclass('public.action_executions')::oid AS executions
                """);
        assertThat(identity.values()).doesNotContainNull();
        return identity;
    }

    private static UUID insertDelivery(JdbcTemplate jdbc, String id, String type,
                                       String action, Integer issue) {
        return jdbc.queryForObject("""
                INSERT INTO webhook_deliveries
                    (delivery_id, event_type, action, repo_full_name, issue_number, payload_hash, payload_json)
                VALUES (?, ?, ?, 'fixture/repository', ?, ?, '{"fixture":true}'::jsonb)
                RETURNING id
                """, UUID.class, id, type, action, issue, "b".repeat(64));
    }

    private static void insertInStatus(JdbcTemplate jdbc, UUID delivery, String key,
                                       String status) {
        boolean processing = status.equals("PROCESSING");
        jdbc.update("""
                INSERT INTO triage_jobs (delivery_id, idempotency_key, issue_updated_at, status,
                    lease_version, locked_by, locked_until, last_heartbeat_at)
                VALUES (?, ?, TIMESTAMPTZ '2026-01-01 00:00:00+00', ?, ?, ?,
                    CASE WHEN ? THEN now() + interval '1 minute' END, CASE WHEN ? THEN now() END)
                """, delivery, key, status, processing ? 1L : 0L, processing ? "worker-fixture" : null,
                processing, processing);
    }

    private static void assertConcurrentConflict(ConfigurableApplicationContext context, String sql,
                                                 UUID firstId, UUID secondId, Object shared,
                                                 String constraint) throws Exception {
        var jdbc = jdbc(context);
        var dataSource = context.getBean(DataSource.class);
        try (var first = dataSource.getConnection(); var second = dataSource.getConnection()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            int firstPid = first.unwrap(PGConnection.class).getBackendPID();
            int secondPid = second.unwrap(PGConnection.class).getBackendPID();
            assertThat(firstPid).isNotEqualTo(secondPid);
            try (var initial = first.createStatement(); var bound = second.createStatement()) {
                initial.execute("SET LOCAL statement_timeout = '10s'");
                bound.execute("SET LOCAL statement_timeout = '10s'");
            }
            var inserter = Executors.newSingleThreadExecutor();
            try {
                insertPair(first, sql, firstId, shared);
                Future<PSQLException> contender = inserter.submit(() -> {
                    try {
                        insertPair(second, sql, secondId, shared);
                        second.commit();
                        throw new AssertionError("Both competing inserts committed");
                    } catch (PSQLException failure) {
                        second.rollback();
                        return failure;
                    }
                });
                await("the second insert to wait on the first PostgreSQL transaction", Duration.ofSeconds(5),
                        () -> Boolean.TRUE.equals(jdbc.queryForObject(
                                "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, firstPid, secondPid)));
                first.commit();
                var conflict = contender.get(10, TimeUnit.SECONDS);
                assertThat(conflict.getSQLState()).isEqualTo("23505");
                assertThat(conflict.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
            } finally {
                // Release PostgreSQL's lock before joining the contender or closing its connection.
                try {
                    first.rollback();
                } finally {
                    inserter.shutdown();
                    if (!inserter.awaitTermination(12, TimeUnit.SECONDS)) {
                        inserter.shutdownNow();
                        throw new AssertionError("Concurrent insert did not terminate");
                    }
                }
            }
        }
    }

    private static void insertPair(Connection connection, String sql, UUID id, Object shared) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setObject(1, id);
            statement.setObject(2, shared);
            statement.executeUpdate();
        }
    }

    private static void rejected(ThrowingCallable operation, String state,
                                 String constraint) {
        assertThatThrownBy(operation).hasCauseInstanceOf(PSQLException.class)
                .satisfies(failure -> {
                    var sql = (PSQLException) failure.getCause();
                    assertThat(sql.getSQLState()).isEqualTo(state);
                    if (constraint != null) {
                        assertThat(sql.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
                    }
                });
    }

    private SpringApplication application(RuntimeRole role, String password) {
        return PostgresFixture.application(POSTGRES, jdbcUrl, role, password,
                role == RuntimeRole.API ? UUID.randomUUID().toString() : null);
    }

    private static void assertExternalClientsInactive(ConfigurableApplicationContext context) {
        assertThat(context.getBeansOfType(com.akshay.triageagent.queue.QueueWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(com.akshay.triageagent.queue.TriageProcessor.class)).isEmpty();
        assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
        assertThat(context.getBeansOfType(Client.class)).isEmpty();
        assertThat(context.getBeansOfType(ClientRegistrationRepository.class))
                .hasSize(context.getEnvironment().matchesProfiles("api") ? 1 : 0);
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

    private static URI managementAddress(ConfigurableApplicationContext context) {
        assertThat(context.getEnvironment().getRequiredProperty("local.management.port")).isNotEqualTo(
                context.getEnvironment().getRequiredProperty("local.server.port"));
        return URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.management.port"));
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

    @Test void upgradeNinePreservesHistoryAndFreezesOrdering() {
        var jdbc=fixtureJdbc();
        var source=jdbc.getDataSource();
        Flyway.configure().dataSource(source).target("9").load().migrate();
        UUID job=insertRunFixtureJob(jdbc,"historical","a");
        insertProposal(jdbc,insertRun(jdbc,job,1),job,"PENDING_APPROVAL");
        String query="SELECT j.id,j.issue_updated_at,d.received_at,d.repository_key FROM triage_jobs j JOIN webhook_deliveries d ON d.id=j.delivery_id";
        var before=jdbc.queryForList(query);
        assertThat(Flyway.configure().dataSource(source).load().migrate().migrationsExecuted).isEqualTo(3);
        rejected(()->jdbc.update("UPDATE triage_jobs SET issue_updated_at=issue_updated_at+interval '1 second'"),
                "23514","immutable_job_event");
        rejected(()->jdbc.update("UPDATE webhook_deliveries SET received_at=received_at+interval '1 second'"),
                "23514","immutable_delivery_event");
        assertThat(jdbc.update("UPDATE triage_jobs SET next_run_at=now(),status=status")).isOne();
        assertThat(jdbc.queryForList(query)).isEqualTo(before);
        UUID replacement=insertRun(jdbc,job,2);
        rejected(()->jdbc.update("UPDATE proposed_actions SET run_id=?",replacement),
                "23514","immutable_proposal_event");
        UUID unused=insertRunFixtureJob(jdbc,"unreferenced","b");
        rejected(()->jdbc.update("UPDATE triage_jobs SET id=gen_random_uuid() WHERE id=?",unused),
                "23514","immutable_job_event");
        rejected(()->jdbc.update("UPDATE webhook_deliveries SET repo_full_name='other/repo' WHERE id IN (SELECT delivery_id FROM triage_jobs WHERE id=?)",unused),
                "23514","immutable_delivery_event");
        insertRun(jdbc,unused,1);
        rejected(()->jdbc.update("UPDATE triage_runs SET issue_number=43 WHERE job_id=?",unused),
                "23514","immutable_run_event");
    }
}
