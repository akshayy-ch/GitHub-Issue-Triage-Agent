package com.akshay.triageagent.config;

import java.util.List;
import java.util.TimeZone;
import java.util.function.BiFunction;

import jakarta.validation.Validation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.validation.beanvalidation.SpringValidatorAdapter;

public final class DatabaseStartupInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseStartupInitializer.class);
    private static final List<String> ALTERNATE_CONNECTION_SETTINGS = List.of(
            "spring.datasource.jndi-name", "spring.datasource.type",
            "spring.datasource.hikari.jdbc-url", "spring.datasource.hikari.username",
            "spring.datasource.hikari.password", "spring.datasource.hikari.data-source-class-name",
            "spring.datasource.hikari.data-source-jndi", "spring.datasource.hikari.data-source-properties",
            "spring.flyway.url", "spring.flyway.user", "spring.flyway.password"
    );

    private final BiFunction<DataSourceProperties, SchemaRequirement, StartupReadiness.Probe> probeFactory;

    public DatabaseStartupInitializer() {
        this(JdbcReadinessProbe::new);
    }

    DatabaseStartupInitializer(BiFunction<DataSourceProperties, SchemaRequirement, StartupReadiness.Probe> probeFactory) {
        this.probeFactory = probeFactory;
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        // Set both the JVM property and the cached default before pgJDBC opens a connection.
        System.setProperty("user.timezone", "UTC");
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        var environment = context.getEnvironment();
        var binder = Binder.get(environment);
        RuntimeRole role = binder.bindOrCreate("triage.runtime", RuntimeProperties.class).role();
        rejectAlternativeConnections(binder);

        StartupProperties startup;
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validation = new ValidationBindHandler(new SpringValidatorAdapter(factory.getValidator()));
            startup = binder.bindOrCreate("triage.startup", Bindable.of(StartupProperties.class), validation);
        } catch (BindException ignored) {
            throw new IllegalStateException("triage.startup requires positive durations and a retry interval shorter than the database timeout");
        }
        DataSourceProperties database;
        try {
            database = binder.bindOrCreate("spring.datasource", DataSourceProperties.class);
        } catch (BindException ignored) {
            throw new IllegalStateException("spring.datasource configuration could not be bound");
        }
        DatabaseConfiguration.requireExplicitConnection(database);
        SchemaRequirement schema = switch (role) {
            case API -> SchemaRequirement.NONE;
            case WORKER, EXECUTOR -> new FlywaySchemaRequirement();
        };
        var probe = probeFactory.apply(database, schema);
        var readiness = new StartupReadiness();
        readiness.await(role, startup, probe);
        if (role == RuntimeRole.API) {
            HealthIndicator health = () -> readiness.healthy(probe) ? Health.up().build() : Health.down().build();
            context.getBeanFactory().registerSingleton("postgresHealthIndicator", health);
        }
        context.addApplicationListener(event -> {
            if (event instanceof ApplicationReadyEvent ready && ready.getApplicationContext() == context) {
                LOG.info("Startup complete for {}", role);
            }
        });
    }

    private static void rejectAlternativeConnections(Binder binder) {
        for (String property : ALTERNATE_CONNECTION_SETTINGS) {
            try {
                if (binder.bind(property, String.class).isBound()
                        || property.endsWith(".data-source-properties")
                        && binder.bind(property, Bindable.mapOf(String.class, String.class)).isBound()) {
                    throw new IllegalStateException(property + " cannot override the shared database connection");
                }
            } catch (BindException ignored) {
                throw new IllegalStateException(property + " cannot override the shared database connection");
            }
        }
    }
}
