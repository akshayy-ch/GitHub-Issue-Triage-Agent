package com.akshay.triageagent.config;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

final class JdbcReadinessProbe implements StartupReadiness.Probe {
    private static final Set<String> RESERVED_OPTIONS = Set.of(
            "user", "password", "connecttimeout", "logintimeout", "sockettimeout",
            "querytimeout", "cancelsignaltimeout"
    );

    private final DataSourceProperties database;
    private final SchemaRequirement schema;
    private final Connector connector;

    JdbcReadinessProbe(DataSourceProperties database, SchemaRequirement schema) {
        this(database, schema, DriverManager::getConnection);
    }

    JdbcReadinessProbe(DataSourceProperties database, SchemaRequirement schema, Connector connector) {
        validateUrl(database.getUrl());
        this.database = database;
        this.schema = schema;
        this.connector = connector;
    }

    @Override
    public SchemaRequirement.State check(Duration budget) throws SQLException {
        // PGJDBC connect, socket and statement timeouts use whole seconds.
        long seconds = Math.max(1, budget.toSeconds());
        String timeout = Long.toString(seconds);
        var properties = new Properties();
        properties.setProperty("user", database.getUsername());
        properties.setProperty("password", database.getPassword());
        properties.setProperty("connectTimeout", timeout);
        properties.setProperty("loginTimeout", timeout);
        properties.setProperty("socketTimeout", timeout);
        properties.setProperty("queryTimeout", timeout);
        properties.setProperty("cancelSignalTimeout", timeout);

        var phase = Phase.CONNECT;
        try (Connection connection = connector.connect(database.getUrl(), properties)) {
            phase = Phase.STATEMENT_SETUP;
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(Math.toIntExact(seconds));
                phase = Phase.QUERY;
                try (var result = statement.executeQuery("SELECT 1")) {
                    phase = Phase.RESULT;
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new SQLException("Unexpected database probe result");
                    }
                    phase = Phase.CLOSE;
                }
            }
            if (schema == SchemaRequirement.NONE) {
                return SchemaRequirement.State.READY;
            }
            phase = Phase.SCHEMA;
            connection.setReadOnly(true);
            var state = schema.inspect(connection);
            phase = Phase.CLOSE;
            return state;
        } catch (SQLException failure) {
            // Implicit cleanup preserves the primary exception and does not change the phase.
            throw new Failure(phase, failure);
        }
    }

    enum Phase {
        CONNECT, STATEMENT_SETUP, QUERY, RESULT, SCHEMA, CLOSE
    }

    static final class Failure extends SQLException {
        private final Phase phase;
        private final String exceptionClass;
        private final String nestedClass;

        private Failure(Phase phase, SQLException failure) {
            super(null, StartupReadiness.sanitizedState(failure));
            this.phase = phase;
            this.exceptionClass = failure.getClass().getName();
            this.nestedClass = StartupReadiness.exceptionClass(failure.getCause());
        }

        String diagnostic(boolean retryable) {
            return StartupReadiness.diagnostic(phase.name(), getSQLState(), exceptionClass, nestedClass, retryable);
        }
    }

    private static void validateUrl(String url) {
        try {
            if (url != null && url.startsWith("jdbc:postgresql:")) {
                int authorityStart = "jdbc:postgresql://".length();
                if (url.startsWith("jdbc:postgresql://")) {
                    int slash = url.indexOf('/', authorityStart);
                    if (slash < 0) {
                        throw new IllegalArgumentException();
                    }
                    for (String host : url.substring(authorityStart, slash).split(",", -1)) {
                        URI address = URI.create("postgresql://" + host);
                        if (address.getHost() == null || address.getRawUserInfo() != null
                                || address.getRawQuery() != null || address.getRawFragment() != null
                                || address.getPort() == 0 || address.getPort() > 65535 || host.endsWith(":")) {
                            throw new IllegalArgumentException();
                        }
                    }
                }
                int query = url.indexOf('?');
                if (query >= 0) {
                    for (String parameter : url.substring(query + 1).split("&")) {
                        String[] parts = parameter.split("=", 2);
                        String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                        if (RESERVED_OPTIONS.contains(key)) {
                            throw new IllegalArgumentException();
                        }
                        if (parts.length == 2) {
                            URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                        }
                    }
                }
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // Report only the property name. URLs can contain credential values.
        }
        throw new IllegalStateException("spring.datasource.url must be a valid PostgreSQL JDBC URL without embedded credentials or probe timeout options");
    }

    @FunctionalInterface
    interface Connector {
        Connection connect(String url, Properties properties) throws SQLException;
    }
}
