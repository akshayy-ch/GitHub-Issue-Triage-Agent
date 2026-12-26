package com.akshay.triageagent.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static com.akshay.triageagent.config.SchemaRequirement.State.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class StartupReadinessTests {
    private static final String MARKER = "synthetic-jdbc-secret-marker";
    private static final StartupProperties SETTINGS = new StartupProperties(Duration.ofMillis(400), Duration.ofMillis(5));
    private final StartupReadiness readiness = new StartupReadiness();

    @Test
    void apiChecksConnectivityWithoutInspectingMigrationHistory() throws SQLException {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        var result = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(1);
        var database = new DataSourceProperties();
        database.setUrl("jdbc:postgresql://localhost:5433/fixture");
        database.setUsername("fixture");
        database.setPassword(MARKER);
        var probe = new JdbcReadinessProbe(database, SchemaRequirement.NONE, (url, properties) -> {
            assertThat(url).isEqualTo(database.getUrl());
            assertThat(properties.getProperty("password")).isEqualTo(MARKER);
            assertThat(properties.getProperty("connectTimeout")).isEqualTo("1");
            assertThat(properties.getProperty("socketTimeout")).isEqualTo("1");
            return connection;
        });

        readiness.await(RuntimeRole.API, SETTINGS, probe);

        var ordered = inOrder(statement, result, connection);
        ordered.verify(statement).setQueryTimeout(1);
        ordered.verify(statement).executeQuery("SELECT 1");
        ordered.verify(result).close();
        ordered.verify(statement).close();
        ordered.verify(connection).close();
        verify(connection, never()).setReadOnly(true);
    }

    @Test
    void closesConnectionAndStatementAfterQueryFailure() throws SQLException {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenThrow(new SQLException(MARKER, "28P01"));
        var database = new DataSourceProperties();
        database.setUrl("jdbc:postgresql:fixture");
        database.setUsername("fixture");
        database.setPassword(MARKER);
        var probe = new JdbcReadinessProbe(database, SchemaRequirement.NONE, (url, properties) -> connection);
        assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, probe))
                .hasMessageStartingWith("PostgreSQL authentication failed ")
                .satisfies(failure -> assertThat(failure.getMessage()).contains("phase=QUERY", "sqlState=28P01", "retryable=false")).hasNoCause();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void refusesEmbeddedCredentialWithoutEchoingIt() {
        var database = new DataSourceProperties();
        database.setUrl("jdbc:postgresql://localhost:5433/fixture?%70assword=" + MARKER);
        assertThatThrownBy(() -> new JdbcReadinessProbe(database, SchemaRequirement.NONE))
                .hasMessageContaining("without embedded credentials")
                .hasMessageNotContaining(MARKER);
    }

    @Test
    void rejectsInvalidPortBeforeCallingTheDriver() {
        var database = new DataSourceProperties();
        database.setUrl("jdbc:postgresql://localhost:" + MARKER + "/fixture");
        assertThatThrownBy(() -> new JdbcReadinessProbe(database, SchemaRequirement.NONE))
                .hasMessageContaining("valid PostgreSQL JDBC URL")
                .hasMessageNotContaining(MARKER);
    }

    @Test
    void retriesTemporaryFailureThenSucceeds() {
        var attempts = new AtomicInteger();
        readiness.await(RuntimeRole.API, SETTINGS, budget -> {
            if (attempts.incrementAndGet() == 1) {
                throw new SQLException(MARKER, "08001");
            }
            return READY;
        });
        assertThat(attempts).hasValue(2);
    }

    @Test
    void boundsRepeatedNetworkFailures() {
        assertTimeout(Duration.ofSeconds(3), () ->
                assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
                    throw new SQLException(MARKER, "08001");
                })).hasMessage("Authenticated PostgreSQL readiness timed out").hasNoCause());
    }

    @Test
    void boundsAStuckDriverWithoutWaitingForItsShutdown() {
        var release = new CountDownLatch(1);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                    assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
                        while (release.getCount() > 0) {
                            try {
                                release.await();
                            } catch (InterruptedException ignored) {
                                // Simulate a driver that cannot cancel a blocked network operation.
                            }
                        }
                        return READY;
                    })).hasMessage("Authenticated PostgreSQL readiness timed out"));
        } finally {
            release.countDown();
        }
    }

    @Test
    void stopsOnFirstConfirmedAuthenticationFailure() {
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
            attempts.incrementAndGet();
            throw new SQLException(MARKER, "28P01");
        })).hasMessageStartingWith("PostgreSQL authentication failed ")
                .satisfies(failure -> assertThat(failure.getMessage()).contains("sqlState=28P01", "retryable=false")).hasNoCause();
        assertThat(attempts).hasValue(1);
    }

    @Test
    void stopsOnAnInvalidDatabaseWithoutEchoingItsName() {
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
            attempts.incrementAndGet();
            throw new SQLException(MARKER, "3D000");
        })).hasMessageStartingWith("PostgreSQL readiness failed with a non-retryable database or configuration error ")
                .satisfies(failure -> assertThat(failure.getMessage()).contains("sqlState=3D000", "retryable=false")).hasNoCause();
        assertThat(attempts).hasValue(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"08synthetic-secret", "28p01", "2202", "2$023"})
    void rejectsMalformedStateWithoutLoggingIt(String state, CapturedOutput output) {
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> readiness.await(RuntimeRole.WORKER, SETTINGS, budget -> {
            attempts.incrementAndGet();
            throw new SQLException(MARKER, state);
        })).satisfies(failure -> assertThat(failure.getMessage()).contains("sqlState=UNKNOWN", "retryable=false"))
                .hasMessageNotContaining(MARKER).hasNoCause();
        assertThat(attempts).hasValue(1);
        assertThat(output.getAll()).doesNotContain(MARKER, "08synthetic-secret");
    }

    @Test
    void reportsConnectionPhaseAndNestedClassWithoutRetrying22023(CapturedOutput output) {
        var attempts = new AtomicInteger();
        var probe = new JdbcReadinessProbe(database(), SchemaRequirement.NONE, (url, properties) -> {
            attempts.incrementAndGet();
            throw new SQLException(MARKER, "22023", new IllegalArgumentException(MARKER));
        });
        assertThatThrownBy(() -> readiness.await(RuntimeRole.WORKER, SETTINGS, probe))
                .satisfies(failure -> assertThat(failure.getMessage()).contains("phase=CONNECT", "sqlState=22023", "exception=java.sql.SQLException",
                        "nestedClass=java.lang.IllegalArgumentException", "retryable=false"))
                .hasMessageNotContaining(MARKER).hasMessageNotContaining("jdbc:postgresql:").hasNoCause();
        assertThat(attempts).hasValue(1);
        assertThat(output.getAll()).doesNotContain(MARKER);
    }

    @Test
    void preservesPrimaryQueryFailureWhenCleanupAlsoFails() throws SQLException {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenThrow(new SQLException(MARKER, "22023"));
        doThrow(new SQLException(MARKER, "08006")).when(statement).close();
        var probe = new JdbcReadinessProbe(database(), SchemaRequirement.NONE, (url, properties) -> connection);

        assertThatThrownBy(() -> readiness.await(RuntimeRole.WORKER, SETTINGS, probe))
                .satisfies(failure -> assertThat(failure.getMessage()).contains("phase=QUERY", "sqlState=22023", "retryable=false"))
                .hasMessageNotContaining(MARKER).hasMessageNotContaining("08006").hasNoCause()
                .satisfies(failure -> assertThat(failure.getSuppressed()).isEmpty());
        verify(connection).close();
    }

    @Test
    void reportsCloseFailureAfterSuccessfulQuery() throws SQLException {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        var result = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT 1")).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(1);
        doThrow(new SQLException(MARKER, "08004")).when(result).close();
        var probe = new JdbcReadinessProbe(database(), SchemaRequirement.NONE, (url, properties) -> connection);

        assertThatThrownBy(() -> readiness.await(RuntimeRole.WORKER, SETTINGS, probe))
                .satisfies(failure -> assertThat(failure.getMessage()).contains("phase=CLOSE", "sqlState=08004", "retryable=false"))
                .hasMessageNotContaining(MARKER).hasNoCause();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void logsOnlySanitizedMetadataOnRetry(CapturedOutput output) {
        var attempts = new AtomicInteger();
        var probe = new JdbcReadinessProbe(database(), SchemaRequirement.NONE, (url, properties) -> {
            if (attempts.incrementAndGet() < 3) {
                throw new SQLException(MARKER, "08001", new IllegalStateException(MARKER));
            }
            throw new SQLException(MARKER, "22023");
        });
        assertThatThrownBy(() -> readiness.await(RuntimeRole.WORKER, SETTINGS, probe))
                .satisfies(failure -> assertThat(failure.getMessage()).contains("phase=CONNECT", "sqlState=22023")).hasNoCause();
        assertThat(output.getAll()).containsOnlyOnce("sqlState=08001")
                .contains("phase=CONNECT", "nestedClass=java.lang.IllegalStateException", "retryable=true")
                .doesNotContain(MARKER, "jdbc:postgresql:");
    }

    private static DataSourceProperties database() {
        var database = new DataSourceProperties();
        database.setUrl("jdbc:postgresql://localhost:5433/fixture");
        database.setUsername("fixture");
        database.setPassword(MARKER);
        return database;
    }

    @Test
    void preservesInterruptedStatus() {
        var calls = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
                calls.incrementAndGet();
                return READY;
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("PostgreSQL startup readiness interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(calls).hasValue(0);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptsCallerWhileProbeIsOutstanding() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var settings = new StartupProperties(Duration.ofSeconds(30), Duration.ofSeconds(1));
        var task = new FutureTask<Void>(() -> {
            assertThatThrownBy(() -> readiness.await(RuntimeRole.API, settings, budget -> {
                entered.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new AssertionError("Probe release timed out");
                    }
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                } finally {
                    exited.countDown();
                }
                return READY;
            })).isInstanceOf(IllegalStateException.class)
                    .hasMessage("PostgreSQL startup readiness interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            return null;
        });
        var caller = Thread.ofPlatform().daemon().start(task);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            task.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            caller.join(5000);
            assertThat(caller.isAlive()).isFalse();
            if (entered.getCount() == 0) {
                assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void rejectsReadyWhenProbeInterruptsCallerBeforeReturning() {
        var caller = Thread.currentThread();
        try {
            assertThatThrownBy(() -> readiness.await(RuntimeRole.API, SETTINGS, budget -> {
                caller.interrupt();
                return READY;
            })).isInstanceOf(IllegalStateException.class)
                    .hasMessage("PostgreSQL startup readiness interrupted");
            assertThat(caller.isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void waitsForRequiredSchemaWithoutTreatingConnectivityAsReadiness() {
        var checks = new AtomicInteger();
        readiness.await(RuntimeRole.WORKER, SETTINGS, budget -> checks.incrementAndGet() == 1 ? INCOMPLETE : READY);
        assertThat(checks).hasValue(2);
    }

    @Test
    void failsClosedForFailedMigration() {
        var checks = new AtomicInteger();
        assertThatThrownBy(() -> readiness.await(RuntimeRole.EXECUTOR, SETTINGS, budget -> {
            checks.incrementAndGet();
            return FAILED;
        })).hasMessage("Required database schema is incompatible or has failed migrations");
        assertThat(checks).hasValue(1);
    }

    @Test
    void boundsWaitingForMissingOrIncompleteSchema() {
        assertTimeout(Duration.ofSeconds(3), () ->
                assertThatThrownBy(() -> readiness.await(RuntimeRole.EXECUTOR, SETTINGS, budget -> INCOMPLETE))
                        .hasMessage("Required database schema readiness timed out"));
    }
}
