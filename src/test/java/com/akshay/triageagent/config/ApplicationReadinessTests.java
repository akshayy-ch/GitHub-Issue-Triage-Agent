package com.akshay.triageagent.config;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static com.akshay.triageagent.config.RuntimeRoleIsolationTests.application;
import static com.akshay.triageagent.config.RuntimeRoleIsolationTests.useTestProbe;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ApplicationReadinessTests {

    @ParameterizedTest
    @CsvSource({"api,true", "worker,false", "executor,false"})
    void verifiesConnectivityBeforeBootInitializesRoleMigrations(String role, boolean migrates) {
        var probed = new AtomicBoolean();
        var migrated = new AtomicBoolean();
        var app = application(Map.of("TRIAGE_RUNTIME_ROLE", role));
        RuntimeRoleIsolationTests.useTestInitializer(app, new DatabaseStartupInitializer((database, schema) -> {
            if (migrates) {
                assertThat(schema).isSameAs(SchemaRequirement.NONE);
            } else {
                assertThat(schema).isInstanceOf(FlywaySchemaRequirement.class);
            }
            return budget -> {
                probed.set(true);
                return SchemaRequirement.State.READY;
            };
        }));
        app.addInitializers(context -> {
            var beans = (GenericApplicationContext) context;
            beans.registerBean(DataSource.class, () -> mock(DataSource.class));
            beans.registerBean("fixtureMigrationStrategy", FlywayMigrationStrategy.class,
                    () -> flyway -> {
                        assertThat(probed).isTrue();
                        migrated.set(true);
                    }, definition -> definition.setPrimary(true));
        });

        try (var context = app.run("--spring.flyway.enabled=" + !migrates)) {
            assertThat(probed).isTrue();
            assertThat(migrated.get()).isEqualTo(migrates);
            assertThat(context.getBeansOfType(FlywayMigrationInitializer.class)).hasSize(migrates ? 1 : 0);
            assertThat(context.getBeansOfType(Flyway.class)).hasSize(migrates ? 1 : 0);
        }
    }

    @Test
    void failedReadinessPreventsContextRefreshAndRunnerExecution() {
        var ran = new AtomicBoolean();
        var app = application(Map.of("TRIAGE_RUNTIME_ROLE", "executor"));
        app.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                org.springframework.boot.ApplicationRunner.class, () -> args -> ran.set(true)));
        useTestProbe(app, budget -> {
            throw new SQLException("synthetic-credential-marker", "28P01");
        });
        assertThatThrownBy(app::run).hasMessageStartingWith("PostgreSQL authentication failed ")
                .satisfies(failure -> assertThat(failure.getMessage()).contains("sqlState=28P01", "retryable=false")).hasNoCause();
        assertThat(ran).isFalse();
    }

    @Test
    void exposesOnlyHealthAndSeparatesLivenessFromDatabaseReadiness() throws Exception {
        var databaseUp = new AtomicBoolean(true);
        var app = application(Map.of("TRIAGE_RUNTIME_ROLE", "api"));
        useTestProbe(app, budget -> {
            if (!databaseUp.get()) {
                throw new SQLException("synthetic-credential-marker", "08006");
            }
            return SchemaRequirement.State.READY;
        });
        var management = new java.util.concurrent.atomic.AtomicReference<WebApplicationContext>();
        app.addListeners((org.springframework.context.ApplicationListener<org.springframework.context.event.ContextRefreshedEvent>)
                event -> {
                    if (event.getApplicationContext() instanceof WebApplicationContext web && web.getParent()!=null)
                        management.set(web);
                });
        try (var context = app.run("--server.port=0")) {
            var publicMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext)context).apply(springSecurity()).build();
            publicMvc.perform(get("/actuator/health")).andExpect(status().isForbidden());
            var mvc = MockMvcBuilders.webAppContextSetup(management.get()).apply(springSecurity())
                    .defaultRequest(get("/").with(req -> { req.setLocalPort(8081); return req; })).build();
            mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
            mvc.perform(get("/actuator/health")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.groups").value(containsInAnyOrder("liveness", "readiness")))
                    .andExpect(jsonPath("$.details").doesNotExist())
                    .andExpect(jsonPath("$.components").doesNotExist());
            for (String path : new String[]{"/liveness", "/readiness"}) {
                mvc.perform(get("/actuator/health" + path)).andExpect(status().isOk())
                        .andExpect(content().json("{\"status\":\"UP\"}", org.springframework.test.json.JsonCompareMode.STRICT));
            }
            mvc.perform(get("/actuator/env")).andExpect(status().isForbidden());
            mvc.perform(get("/actuator/health/postgres")).andExpect(status().isForbidden());
            mvc.perform(get("/unrelated")).andExpect(status().isForbidden());
            AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value("OUT_OF_SERVICE"));
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
            databaseUp.set(false);
            mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable())
                    .andExpect(content().json("{\"status\":\"DOWN\"}", org.springframework.test.json.JsonCompareMode.STRICT));
        }
    }

    @Test
    void bindsRealEnvironmentOverridesAndDefaults() {
        try (var context = application(Map.of("TRIAGE_RUNTIME_ROLE", "worker")).run()) {
            assertThat(context.getBean(StartupProperties.class))
                    .isEqualTo(new StartupProperties(Duration.ofSeconds(60), Duration.ofSeconds(2)));
        }
        try (var context = application(Map.of("TRIAGE_RUNTIME_ROLE", "worker",
                "TRIAGE_STARTUP_DATABASETIMEOUT", "12s", "TRIAGE_STARTUP_RETRYINTERVAL", "250ms")).run()) {
            assertThat(context.getBean(StartupProperties.class))
                    .isEqualTo(new StartupProperties(Duration.ofSeconds(12), Duration.ofMillis(250)));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"api", "worker", "executor"})
    void establishesUtcBeforeFirstProbeFromANonUtcJvm(String role) {
        String originalProperty = System.getProperty("user.timezone");
        var originalZone = TimeZone.getDefault();
        var observed = new java.util.concurrent.atomic.AtomicReference<String>();
        try {
            System.setProperty("user.timezone", "Asia/Calcutta");
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
            var app = application(Map.of("TRIAGE_RUNTIME_ROLE", role));
            useTestProbe(app, budget -> {
                observed.set(TimeZone.getDefault().getID() + "/" + System.getProperty("user.timezone"));
                return SchemaRequirement.State.READY;
            });
            try (var context = app.run()) {
                assertThat(observed).hasValue("UTC/UTC");
            }
        } finally {
            TimeZone.setDefault(originalZone);
            if (originalProperty == null) {
                System.clearProperty("user.timezone");
            } else {
                System.setProperty("user.timezone", originalProperty);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0s,1s", "-1s,1s", "10s,0s", "10s,-1s", "1s,1s", "1s,2s"})
    void rejectsInvalidSettingsBeforeOpeningConnection(String timeout, String interval) {
        var checked = new AtomicBoolean();
        var app = application(Map.of("TRIAGE_RUNTIME_ROLE", "executor"));
        useTestProbe(app, budget -> {
            checked.set(true);
            return SchemaRequirement.State.READY;
        });
        assertThatThrownBy(() -> app.run("--triage.startup.database-timeout=" + timeout,
                "--triage.startup.retry-interval=" + interval)).hasMessageContaining("triage.startup requires positive durations");
        assertThat(checked).isFalse();
    }
}
