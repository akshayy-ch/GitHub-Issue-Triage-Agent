package com.akshay.triageagent.webhook;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.akshay.triageagent.PostgresFixture;
import com.akshay.triageagent.config.RuntimeRole;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.akshay.triageagent.webhook.SignedFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@Isolated("Boot establishes JVM-wide UTC")
@Execution(ExecutionMode.SAME_THREAD)
@ExtendWith(OutputCaptureExtension.class)
class WebhookIngestionIT {
    private static final String SECRET = UUID.randomUUID().toString();
    private static final String PASSWORD = UUID.randomUUID().toString();
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.16")
            .withUsername("webhook_fixture").withPassword(PASSWORD)
            .withEnv("POSTGRES_INITDB_ARGS", "--auth-host=scram-sha-256").withReuse(false);

    private ConfigurableApplicationContext api;
    private JdbcTemplate jdbc;
    private HttpClient http;
    private URI endpoint;
    private TimeZone zone;
    private String timezoneProperty;

    @BeforeEach
    void start() throws Exception {
        zone = TimeZone.getDefault();
        timezoneProperty = System.getProperty("user.timezone");
        String url = PostgresFixture.newDatabase(POSTGRES);
        api = PostgresFixture.application(POSTGRES, url, RuntimeRole.API, PASSWORD, SECRET).run(
                "--triage.github.repository.owner=Test-Fixtures", "--triage.github.repository.name=Triage-Fixture",
                "--triage.bot-logins=Ci[bot],OTHER", "--triage.queue.max-attempts=7",
                "--spring.datasource.hikari.connection-timeout=1500", "--spring.datasource.hikari.minimum-idle=0");
        int port = ((ServletWebServerApplicationContext) api).getWebServer().getPort();
        endpoint = URI.create("http://127.0.0.1:" + port + "/webhooks/github");
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        jdbc = api.getBean(JdbcTemplate.class);
    }

    @AfterEach
    void close() throws InterruptedException {
        try {
            if (http != null) {
                http.shutdownNow();
                assertThat(http.awaitTermination(Duration.ofSeconds(5))).isTrue();
            }
        } finally {
            try {
                if (api != null) {
                    api.close();
                }
            } finally {
                TimeZone.setDefault(zone);
                if (timezoneProperty == null) {
                    System.clearProperty("user.timezone");
                } else {
                    System.setProperty("user.timezone", timezoneProperty);
                }
            }
        }
    }

    private HttpRequest.Builder request(String delivery, String event, byte[] body) throws Exception {
        return HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("X-GitHub-Delivery", delivery)
                .header("X-GitHub-Event", event).header("X-Hub-Signature-256", signature(SECRET, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    }

    private String send(HttpRequest.Builder request, int expected) throws Exception {
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("response %s", response.body()).isEqualTo(expected);
        return response.body();
    }

    private void expect(String id, String event, String body, int code, String status) throws Exception {
        assertThat(send(request(id, event, bytes(body)), code)).isEqualTo(json(status));
    }

    private static String json(String status) {
        return "{\"status\":\"" + status + "\"}";
    }

    private void counts(int deliveries, int jobs) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries", Long.class)).isEqualTo((long) deliveries);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM triage_jobs", Long.class)).isEqualTo((long) jobs);
    }

    @Test
    void signedDeliveryPersistsOriginalBytesAndCoalescesCanonicalRevision(CapturedOutput logs) throws Exception {
        expect("one", "issues", ISSUE, 202, "enqueued");
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(ISSUE)));
        var row = jdbc.queryForMap("""
                SELECT d.delivery_id, d.event_type, d.action, d.repo_full_name, d.issue_number, d.payload_hash,
                    d.payload_json = ?::jsonb AS same_json, j.idempotency_key, j.status, j.max_attempts,
                    j.issue_updated_at = TIMESTAMPTZ '2026-01-02 03:04:05.123457+00' AS revision
                FROM webhook_deliveries d JOIN triage_jobs j ON j.delivery_id = d.id
                """, ISSUE);
        assertThat(row).containsEntry("delivery_id", "one").containsEntry("event_type", "issues")
                .containsEntry("action", "opened").containsEntry("repo_full_name", "Test-Fixtures/Triage-Fixture")
                .containsEntry("issue_number", 42).containsEntry("payload_hash", hash).containsEntry("same_json", true)
                .containsEntry("idempotency_key", "1de1e00a4ee4b8f01d290be898be26ef3a6280db288bd107b5a51e1c675b1b59")
                .containsEntry("status", "PENDING").containsEntry("max_attempts", 7).containsEntry("revision", true);
        expect("one", "issues", ISSUE, 202, "duplicate_delivery");
        expect("other", "issues", ISSUE, 202, "replay_suspected");
        counts(1, 1);
        String equivalent = ISSUE.replace("TEST-FIXTURES", "test-fixtures")
                .replace("03:04:05.123456789Z", "04:04:05.123456789+01:00");
        expect("two", "issues", equivalent, 202, "duplicate_active_job");
        counts(2, 1);
        expect("three", "issues", ISSUE.replace("789Z", "790Z"), 202, "enqueued");
        assertThat(jdbc.update("UPDATE triage_jobs SET status='SUCCEEDED'")).isEqualTo(2);
        expect("four", "issues", ISSUE.replace("opened", "reopened").replace("01-02T", "01-03T"), 202, "enqueued");
        counts(4, 3);
        assertThat(logs.getAll()).doesNotContain(SECRET, PASSWORD, "synthetic-title-marker", signature(SECRET, bytes(ISSUE)));
    }

    @Test
    void expiryUsesDatabaseTimeAndDoesNotExpireDeliveryIdentity() throws Exception {
        seedCompletedDelivery("original", ISSUE, 9);
        expect("early", "issues", ISSUE, 202, "replay_suspected");

        String old = ISSUE.replace("789Z", "790Z");
        seedCompletedDelivery("expired", old, 10);
        expect("expired", "issues", old, 202, "duplicate_delivery");
        expect("late", "issues", old, 202, "enqueued");
        counts(3, 3);
    }

    private void seedCompletedDelivery(String id, String payload, int minutes) throws Exception {
        var issue = IssueEvent.parse(bytes(payload)).orElseThrow();
        String repo = "Test-Fixtures/Triage-Fixture";
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(payload)));
        // V10 freezes received_at at insertion. EnqueueService explicitly supplies the current time.
        assertThat(jdbc.update("""
                WITH delivery AS (
                    INSERT INTO webhook_deliveries
                        (delivery_id, event_type, action, repo_full_name, issue_number, payload_hash, payload_json, received_at)
                    VALUES (?, 'issues', ?, ?, ?, ?, ?::jsonb, statement_timestamp() - make_interval(mins => ?))
                    RETURNING id
                )
                INSERT INTO triage_jobs (delivery_id, idempotency_key, issue_updated_at, max_attempts, status)
                SELECT id, ?, ?, 7, 'SUCCEEDED' FROM delivery
                """, id, issue.action(), repo, issue.number(), hash, payload, minutes,
                IngestionKeys.job(repo, issue.number(), issue.action(), issue.updatedAt()),
                java.sql.Timestamp.from(issue.updatedAt()))).isOne();
        assertThat(jdbc.queryForList("""
                SELECT statement_timestamp() - received_at >= make_interval(mins => ?)
                   AND statement_timestamp() - received_at < make_interval(mins => ?)
                FROM webhook_deliveries WHERE payload_hash = ?
                """, Boolean.class, minutes, minutes + 1, hash)).containsExactly(true);
    }

    @Test
    void signedDecisionsValidateOnlyWhatIsNeeded() throws Exception {
        expect("ping", "ping", "", 200, "pong");
        expect("push", "push", "not-json", 202, "ignored_event");
        expect("edit", "issues", "{\"action\":\"edited\"}", 202, "ignored_action");
        expect("foreign", "issues", ISSUE.replace("TEST-FIXTURES", "other"), 202, "foreign_repo");
        expect("bot", "issues", ISSUE.replace("User", "cI[Bot]"), 202, "self_generated");
        for (String invalid : List.of("", "{", "null", ISSUE + "{}", ISSUE.replace(":42", ":\"42\""),
                ISSUE.replace(":42", ":42.5"), ISSUE.replace(":42", ":0"), ISSUE.replace(":42", ":42,\"number\":42"),
                ISSUE.replace("synthetic-title-marker", "\\u0000"),
                ISSUE.replace("updated_at", "other"), ISSUE.replace("sender", "other"),
                ISSUE.replace("repository", "other"), ISSUE.replace("issue\"", "other\""),
                ISSUE.replace("2026-01", "bad"), "{\"action\":\"opened\",\"issue\":null}")) {
            expect("invalid", "issues", invalid, 400, "invalid_payload");
        }
        assertThat(send(request("utf8", "issues", new byte[]{(byte) 0xff}), 400)).isEqualTo(json("invalid_payload"));
        counts(0, 0);
    }

    @Test
    void securityRejectsTamperingAmbiguityAndUnrelatedRoutes() throws Exception {
        byte[] body = bytes(ISSUE);
        String sig = "X-Hub-Signature-256";
        assertThat(send(request("bad", "issues", body).setHeader(sig, "sha256=" + "a".repeat(64)), 401))
                .isEqualTo(json("invalid_signature"));
        send(request("bad", "issues", body).header(sig, signature(SECRET, body)), 401);
        send(request("bad", "issues", body).header("X-GitHub-Event", "ping"), 400);
        send(request("bad", "issues", body).header("X-GitHub-Delivery", "another"), 400);
        send(request("bad", "issues", body).header("Content-Encoding", "gzip"), 415);
        send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()), 401);
        send(request("get", "issues", body).GET(), 403);
        send(request("put", "issues", body).PUT(HttpRequest.BodyPublishers.ofByteArray(body)), 403);
        send(request("other", "issues", body).uri(endpoint.resolve("/webhooks/other")), 403);
        counts(0, 0);
    }

    @Test
    void boundedReadingHandlesChunkedAndDeclaredBodies() throws Exception {
        byte[] max = new byte[1_048_576];
        byte[] oversized = new byte[max.length + 1];
        expectChunked(max, 200, "pong");
        expectChunked(oversized, 413, "body_too_large");
        send(request("large", "issues", oversized), 413);
        counts(0, 0);
    }

    private void expectChunked(byte[] bytes, int status, String reason) throws Exception {
        var chunked = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes));
        assertThat(chunked.contentLength()).isNegative();
        assertThat(send(request("chunk", "ping", bytes).POST(chunked), status)).isEqualTo(json(reason));
    }

    @Test
    void jobFailureRollsBackDeliveryAndDoesNotExposeDatabaseDetails(CapturedOutput logs) throws Exception {
        jdbc.execute("ALTER TABLE triage_jobs ADD CONSTRAINT fixture_failure CHECK (false)");
        expect("retry", "issues", ISSUE, 500, "persistence_failed");
        counts(0, 0);
        assertThat(logs.getAll()).doesNotContain("fixture_failure", "synthetic-title-marker", SECRET, PASSWORD);
        jdbc.execute("ALTER TABLE triage_jobs DROP CONSTRAINT fixture_failure");
        expect("retry", "issues", ISSUE, 202, "enqueued");
        counts(1, 1);
    }

    @Test
    void unavailableFixtureDatabaseReturnsServiceUnavailable() throws Exception {
        var pool = api.getBean(DataSource.class).unwrap(HikariDataSource.class);
        try (var admin = POSTGRES.createConnection(""); var statement = admin.createStatement()) {
            String database = jdbc.queryForObject("SELECT current_database()", String.class);
            assertThat(database).matches("m0_[0-9a-f]{32}");
            statement.setQueryTimeout(5);
            statement.execute("ALTER DATABASE " + database + " ALLOW_CONNECTIONS false");
            try {
                pool.getHikariPoolMXBean().softEvictConnections();
                expect("outage", "issues", ISSUE, 503, "database_unavailable");
            } finally {
                statement.execute("ALTER DATABASE " + database + " ALLOW_CONNECTIONS true");
            }
        }
        counts(0, 0);
    }

    @Test
    @org.junit.jupiter.api.Tag("chaos")
    void hundredConcurrentCopiesOfOneSignedDelivery() throws Exception {
        var request = request("burst", "issues", bytes(ISSUE)).build();
        var start = new java.util.concurrent.CyclicBarrier(100);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            var responses = new java.util.ArrayList<Future<String>>();
            for (int i = 0; i < 100; i++) {
                responses.add(clients.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(202);
                    return response.body();
                }));
            }
            int accepted = 0;
            for (var result : responses) {
                String body = result.get(15, TimeUnit.SECONDS);
                if (body.equals(json("enqueued"))) accepted++;
                else assertThat(body).isEqualTo(json("duplicate_delivery"));
            }
            assertThat(accepted).isOne();
        }
        counts(1, 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentDistinctBodiesCompeteAtTheIntendedUniqueIndex(boolean sameId) throws Exception {
        // SHARE blocks inserts on the selected table but allows both requests to finish replay checks.
        String table = sameId ? "webhook_deliveries" : "triage_jobs";
        var clients = Executors.newFixedThreadPool(2);
        try (var blocker = api.getBean(DataSource.class).getConnection(); var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.setQueryTimeout(5);
            int pid = blocker.unwrap(org.postgresql.PGConnection.class).getBackendPID();
            try {
                statement.execute("LOCK TABLE " + table + " IN SHARE MODE");
                var first = clients.submit(() -> send(request("first", "issues", bytes(ISSUE)), 202));
                var second = clients.submit(() -> send(request(sameId ? "first" : "second", "issues", bytes(ISSUE + " ")), 202));
                awaitBlocked(pid, 2, "relation");
                blocker.commit();
                assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(json("enqueued"),
                                json(sameId ? "duplicate_delivery" : "duplicate_active_job"));
            } finally {
                blocker.rollback();
            }
        } finally {
            clients.shutdownNow();
            assertThat(clients.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        counts(sameId ? 1 : 2, 1);
        assertThat(jdbc.queryForObject("SELECT status FROM triage_jobs", String.class)).isEqualTo("PENDING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void waitingRequestObservesPredecessorEvenAfterTerminalTransition(boolean terminal) throws Exception {
        var client = Executors.newSingleThreadExecutor();
        try {
            // Hold the real service transaction open until PostgreSQL reports the waiting HTTP backend.
            Future<String> waiting = transaction().execute(tx -> {
                int pid = enqueueUncommitted();
                var contender = client.submit(() -> send(request("contender", "issues", bytes(ISSUE)), 202));
                awaitBlocked(pid, 1, "advisory");
                if (terminal) {
                    assertThat(jdbc.update("UPDATE triage_jobs SET status = 'SUCCEEDED'")).isOne();
                }
                return contender;
            });
            assertThat(waiting.get(10, TimeUnit.SECONDS)).isEqualTo(json("replay_suspected"));
        } finally {
            client.shutdownNow();
            assertThat(client.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        counts(1, 1);
        assertThat(jdbc.queryForObject("SELECT delivery_id FROM webhook_deliveries", String.class)).isEqualTo("holder");
        assertThat(jdbc.queryForObject("SELECT status FROM triage_jobs", String.class))
                .isEqualTo(terminal ? "SUCCEEDED" : "PENDING");
    }

    @Test
    void contentionTimesOutAndRollbackReleasesTransactionLock() throws Exception {
        var client = Executors.newSingleThreadExecutor();
        try {
            transaction().executeWithoutResult(tx -> {
                int pid = enqueueUncommitted();
                var waiting = client.submit(() -> send(request("retry", "issues", bytes(ISSUE)), 503));
                awaitBlocked(pid, 1, "advisory");
                try {
                    assertThat(waiting.get(7, TimeUnit.SECONDS)).isEqualTo(json("database_unavailable"));
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                tx.setRollbackOnly();
            });
        } finally {
            client.shutdownNow();
            assertThat(client.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        counts(0, 0);
        expect("retry", "issues", ISSUE, 202, "enqueued");
        counts(1, 1);
    }

    private TransactionTemplate transaction() {
        var template = new TransactionTemplate(api.getBean(PlatformTransactionManager.class));
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setTimeout(12);
        return template;
    }

    private int enqueueUncommitted() {
        int pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
        var service = api.getBean(EnqueueService.class);
        assertThat(service.enqueue("holder", "issues", IssueEvent.parse(bytes(ISSUE)).orElseThrow(), bytes(ISSUE)))
                .isEqualTo(EnqueueService.Result.ENQUEUED);
        return pid;
    }

    private void awaitBlocked(int pid, int count, String type) {
        // A separate autocommit observer avoids cached statistics inside the holder's transaction.
        var observer = api.getBean(DataSource.class);
        long start = System.nanoTime();
        try (var connection = observer.getConnection();
             var query = connection.prepareStatement("""
                     SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted AND locktype = ?
                         AND ? = ANY(pg_blocking_pids(pid))
                     """)) {
            query.setQueryTimeout(2);
            query.setString(1, type);
            query.setInt(2, pid);
            while (System.nanoTime() - start < Duration.ofMillis(1800).toNanos()) {
                try (var rows = query.executeQuery()) {
                    if (rows.next() && rows.getInt(1) == count) {
                        return;
                    }
                }
                Thread.sleep(15);
            }
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        throw new AssertionError("Did not observe " + count + " blocked " + type + " requests");
    }
}
