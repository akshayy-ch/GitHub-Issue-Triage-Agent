package com.akshay.triageagent.config;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StartupReadiness {
    private static final Logger LOG = LoggerFactory.getLogger(StartupReadiness.class);
    private static final Duration ATTEMPT_LIMIT = Duration.ofSeconds(5);
    private static final Duration HEALTH_LIMIT = Duration.ofSeconds(2);

    void await(RuntimeRole role, StartupProperties settings, Probe probe) {
        checkInterrupted();
        LOG.info("Checking authenticated PostgreSQL readiness for {}", role);
        var executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        try {
            long started = System.nanoTime();
            long timeout = settings.databaseTimeout().toNanos();
            boolean schemaPending = false;
            boolean reportedDatabaseRetry = false;
            boolean reportedSchemaWait = false;
            while (true) {
                long remaining = timeout - (System.nanoTime() - started);
                if (remaining <= 0) {
                    throw timedOut(schemaPending);
                }
                Duration budget = Duration.ofNanos(Math.min(remaining, ATTEMPT_LIMIT.toNanos()));
                var attempt = executor.submit(() -> probe.check(budget));
                try {
                    var state = attempt.get(remaining, TimeUnit.NANOSECONDS);
                    // A completed future can return without observing a pending interrupt.
                    checkInterrupted();
                    if (System.nanoTime() - started >= timeout) {
                        throw timedOut(schemaPending);
                    }
                    switch (state) {
                        case READY -> {
                            LOG.info("Authenticated PostgreSQL readiness verified for {}", role);
                            if (role != RuntimeRole.API) {
                                LOG.info("Required schema readiness verified for {}", role);
                            }
                            return;
                        }
                        case FAILED -> throw new IllegalStateException("Required database schema is incompatible or has failed migrations");
                        case INCOMPLETE -> {
                            schemaPending = true;
                            if (!reportedSchemaWait) {
                                LOG.info("Waiting for required database schema for {}", role);
                                reportedSchemaWait = true;
                            }
                        }
                    }
                } catch (ExecutionException failure) {
                    if (!(failure.getCause() instanceof SQLException sql)) {
                        throw new IllegalStateException("PostgreSQL readiness check failed "
                                + diagnostic(failure.getCause(), "UNKNOWN", false));
                    }
                    String state = sanitizedState(sql);
                    boolean retryable = isRetryable(state);
                    String details = sql instanceof JdbcReadinessProbe.Failure probeFailure
                            ? probeFailure.diagnostic(retryable) : diagnostic(sql, state, retryable);
                    if (!retryable) {
                        throw permanentFailure(state, details);
                    }
                    if (!reportedDatabaseRetry) {
                        LOG.info("PostgreSQL is temporarily unavailable for {}; retrying within the startup deadline {}",
                                role, details);
                        reportedDatabaseRetry = true;
                    }
                } catch (TimeoutException ignored) {
                    throw timedOut(schemaPending);
                }
                remaining = timeout - (System.nanoTime() - started);
                if (remaining > 0) {
                    Thread.sleep(Duration.ofNanos(Math.min(remaining, settings.retryInterval().toNanos())));
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw interrupted();
        } catch (ArithmeticException ignored) {
            throw new IllegalStateException("triage.startup durations exceed the supported clock range");
        } finally {
            // Closing this executor would wait for a driver that ignores cancellation.
            executor.shutdownNow();
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw interrupted();
        }
    }

    private static IllegalStateException interrupted() {
        return new IllegalStateException("PostgreSQL startup readiness interrupted");
    }

    boolean healthy(Probe probe) {
        var executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        try {
            return executor.submit(() -> probe.check(HEALTH_LIMIT))
                    .get(HEALTH_LIMIT.toNanos(), TimeUnit.NANOSECONDS) == SchemaRequirement.State.READY;
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException ignored) {
            return false;
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean isRetryable(String state) {
        return state.startsWith("08") && !state.equals("08004")
                || state.equals("57P03") || state.equals("57P01") || state.equals("57014");
    }

    static String sanitizedState(SQLException failure) {
        String state = failure.getSQLState();
        return state != null && state.matches("[A-Z0-9]{5}") ? state : "UNKNOWN";
    }

    static String exceptionClass(Throwable failure) {
        return failure == null ? "none" : failure.getClass().getName();
    }

    private static String diagnostic(Throwable failure, String state, boolean retryable) {
        return diagnostic("UNKNOWN", state, exceptionClass(failure),
                exceptionClass(failure == null ? null : failure.getCause()), retryable);
    }

    static String diagnostic(String phase, String state, String exceptionClass, String nestedClass, boolean retryable) {
        return "[phase=%s, sqlState=%s, exception=%s, nestedClass=%s, retryable=%s]"
                .formatted(phase, state, exceptionClass, nestedClass, retryable);
    }

    private static IllegalStateException permanentFailure(String state, String details) {
        String message = state.startsWith("28") ? "PostgreSQL authentication failed"
                : "PostgreSQL readiness failed with a non-retryable database or configuration error";
        return new IllegalStateException(message + " " + details);
    }

    private static IllegalStateException timedOut(boolean schemaPending) {
        return new IllegalStateException(schemaPending
                ? "Required database schema readiness timed out"
                : "Authenticated PostgreSQL readiness timed out");
    }

    @FunctionalInterface
    interface Probe {
        SchemaRequirement.State check(Duration budget) throws SQLException;
    }
}
