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
                assertSuccessfulMigrations(jdbc(context));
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
                        AND tablename IN ('webhook_deliveries', 'triage_jobs')
                    """, String.class)).contains("idx_deliveries_hash", "uq_active_job", "idx_jobs_due",
                    "idx_jobs_leases", "idx_jobs_delivery");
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
            for (String name : new String[]{"V1__webhook_deliveries.sql", "V2__triage_jobs.sql"}) {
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
            var dataSource = context.getBean(DataSource.class);
            try (var first = dataSource.getConnection(); var second = dataSource.getConnection()) {
                first.setAutoCommit(false);
                second.setAutoCommit(false);
                int firstPid = first.unwrap(PGConnection.class).getBackendPID();
                int secondPid = second.unwrap(PGConnection.class).getBackendPID();
                assertThat(firstPid).isNotEqualTo(secondPid);
                try (var bound = second.createStatement()) {
                    bound.execute("SET LOCAL statement_timeout = '10s'");
                }
                var inserter = Executors.newSingleThreadExecutor();
                try {
                    insertJob(first, firstDelivery, key);
                    var contender = inserter.submit(() -> {
                        try {
                            insertJob(second, secondDelivery, key);
                            second.commit();
                            return "COMMITTED";
                        } catch (SQLException failure) {
                            second.rollback();
                            return failure.getSQLState();
                        }
                    });
                    await("the second insert to wait on the first PostgreSQL transaction", Duration.ofSeconds(5),
                            () -> Boolean.TRUE.equals(jdbc.queryForObject(
                                    "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, firstPid, secondPid)));
                    first.commit();
                    assertThat(contender.get(10, TimeUnit.SECONDS)).isEqualTo("23505");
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
            assertThat(jdbc.queryForList("SELECT delivery_id FROM triage_jobs WHERE idempotency_key = ?", UUID.class, key))
                    .containsExactly(firstDelivery);
        }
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
                        "version", "2", "script", "V2__triage_jobs.sql", "success", true)));
        return history;
    }

    private static Map<String, Object> tableIdentity(JdbcTemplate jdbc) {
        var identity = jdbc.queryForMap("""
                SELECT to_regclass('public.webhook_deliveries')::oid AS deliveries,
                       to_regclass('public.triage_jobs')::oid AS jobs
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

    private static void insertJob(Connection connection, UUID delivery, String key) throws SQLException {
        try (var statement = connection.prepareStatement(JOB_INSERT)) {
            statement.setObject(1, delivery);
            statement.setString(2, key);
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
