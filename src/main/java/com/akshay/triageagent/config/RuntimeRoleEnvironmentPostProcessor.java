package com.akshay.triageagent.config;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.ConfigurationPropertyState;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

public final class RuntimeRoleEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public int getOrder() {
        // Config data, profile groups and JSON properties must be available before selection.
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Binder binder = Binder.get(environment);
        RuntimeRole role = selectRole(binder);
        String roleProfile = role.name().toLowerCase(Locale.ROOT);
        for (String activeProfile : environment.getActiveProfiles()) {
            if (isRoleProfile(activeProfile) && !roleProfile.equals(activeProfile)) {
                throw new IllegalStateException("Active Spring role profiles must match triage.runtime.role");
            }
        }

        rejectNamespace(environment, "spring.ai.google.genai");
        rejectNamespace(environment, "spring.security.oauth2.client");
        var credentials = requireOwnedCredentials(binder, environment, role);
        requireExplicitDatabase(binder);
        String processor = binder.bind("triage.worker.processor", String.class).orElse("fake");
        if (!processor.equals("fake") && !processor.equals("gemini")) {
            throw new IllegalStateException("Unknown triage.worker.processor");
        }
        for (String key : java.util.List.of("GOOGLE_API_KEY", "GOOGLE_APPLICATION_CREDENTIALS",
                "GOOGLE_GENAI_USE_VERTEXAI", "GOOGLE_GENAI_USE_ENTERPRISE", "GOOGLE_CLOUD_PROJECT",
                "GOOGLE_CLOUD_LOCATION", "GOOGLE_GEMINI_BASE_URL", "GOOGLE_VERTEX_BASE_URL",
                "GOOGLE_GENAI_BASE_URL", "GEMINI_BASE_URL", "GEMINI_API_ENDPOINT", "GOOGLE_API_ENDPOINT")) {
            var source = environment.getPropertySources().get("systemEnvironment");
            if (environment.containsProperty(key) || (source != null && source.containsProperty(key))) {
                throw new IllegalStateException("Alternate Google configuration is forbidden");
            }
        }
        rejectNamespace(environment, "spring.ai.vertex.ai");
        rejectNamespace(environment, "google.genai");
        rejectNamespace(environment, "triage.gemini.base-url");
        rejectNamespace(environment, "triage.gemini.endpoint");
        if (processor.equals("gemini")) {
            if (role != RuntimeRole.WORKER || !binder.bind("triage.worker.enabled", Boolean.class).orElse(true)) {
                throw new IllegalStateException("Gemini requires an active worker");
            }
            RoleCredential.GEMINI.validateToken(credentials, environment);
        }

        boolean writer = role == RuntimeRole.EXECUTOR && (org.springframework.util.StringUtils.hasLength(
                credentials.githubExecutionToken()) || RoleCredential.GITHUB_EXECUTION.suppliedInProcessEnvironment(environment));
        if (writer) {
            RoleCredential.GITHUB_EXECUTION.validateToken(credentials, environment);
        } else if (role != RuntimeRole.EXECUTOR) {
            RoleCredential.GITHUB_READ.validateToken(credentials, environment);
        }
        environment.addActiveProfile(roleProfile);
        var boundaries = new HashMap<String, Object>(Map.ofEntries(
                Map.entry("triage.github.writer-active", writer),
                Map.entry("triage.worker.processor", processor),
                Map.entry("spring.main.web-application-type", role == RuntimeRole.API ? "servlet" : "none"),
                Map.entry("spring.ai.model.chat", "none"),
                Map.entry("spring.flyway.enabled", role == RuntimeRole.API),
                Map.entry("spring.flyway.validate-on-migrate", true),
                Map.entry("spring.flyway.clean-disabled", true),
                Map.entry("spring.flyway.baseline-on-migrate", false),
                Map.entry("spring.sql.init.mode", "never"),
                Map.entry("management.endpoints.web.exposure.include", "health"),
                Map.entry("management.endpoint.env.access", "none"),
                Map.entry("management.endpoint.configprops.access", "none"),
                Map.entry("management.health.db.enabled", false),
                Map.entry("management.endpoint.health.show-details", "never"),
                Map.entry("management.endpoint.health.show-components", "never")
        ));
        var process = environment.getPropertySources().get("systemEnvironment");
        if (role != RuntimeRole.API && process!=null && process.containsProperty("TRIAGE_OPERATOR_PASSWORD")) {
            throw new IllegalStateException("Operator authentication belongs to API only");
        }
        if (role == RuntimeRole.API) {
            int port = environment.getProperty("management.server.port", Integer.class, 8081);
            if (port < 1 || port > 65535 || port == environment.getProperty("server.port", Integer.class, 8080))
                throw new IllegalStateException("Separate management port required");
            boundaries.put("management.server.port", port);
            boundaries.put("management.server.address", "127.0.0.1");
            boundaries.put("management.endpoints.web.exposure.include", "health,metrics");
            boundaries.put("management.endpoints.web.discovery.enabled", false);
            boundaries.putAll(Map.of(
                    "server.servlet.session.cookie.http-only", true,
                    "server.servlet.session.cookie.secure", true,
                    "server.servlet.session.cookie.same-site", "lax",
                    "server.servlet.session.timeout", "30m",
                    "server.servlet.session.tracking-modes", "cookie",
                    "server.forward-headers-strategy", "none"
            ));
            boundaries.putAll(Map.of(
                    "management.endpoints.web.base-path", "/actuator",
                    "management.endpoint.health.probes.enabled", true,
                    "management.endpoint.health.group.liveness.include", "livenessState",
                    "management.endpoint.health.group.readiness.include", "readinessState,postgres",
                    "management.endpoint.health.group.liveness.show-details", "never",
                    "management.endpoint.health.group.liveness.show-components", "never",
                    "management.endpoint.health.group.readiness.show-details", "never",
                    "management.endpoint.health.group.readiness.show-components", "never"
            ));
        }
        boolean attended = environment.getProperty("triage.attended",Boolean.class,false);
        if (attended && (environment.containsProperty("logging.file.name") || environment.containsProperty("logging.file.path")))
            throw new IllegalStateException("Attended logging uses the console only");
        if (attended && role != RuntimeRole.EXECUTOR) throw new IllegalStateException("Executor monitor only");
        boundaries.put("logging.structured.format.console", "com.akshay.triageagent.observability.SafeLog"
                + (attended ? "$Attended" : ""));
        boundaries.put("logging.structured.format.file","com.akshay.triageagent.observability.SafeLog");
        boundaries.put("spring.main.banner-mode","off");
        environment.getPropertySources().addFirst(new MapPropertySource("triageRuntimeBoundaries", boundaries));
    }

    private static RuntimeRole selectRole(Binder binder) {
        try {
            RuntimeRole role = binder.bindOrCreate("triage.runtime", RuntimeProperties.class).role();
            if (role != null) {
                return role;
            }
        } catch (BindException ignored) {
            // Binding errors can include the raw input.
        }
        throw new IllegalStateException("triage.runtime.role must select exactly one of api, worker or executor");
    }

    private static boolean isRoleProfile(String profile) {
        for (RuntimeRole role : RuntimeRole.values()) {
            if (role.name().equalsIgnoreCase(profile)) {
                return true;
            }
        }
        return false;
    }

    private static void rejectNamespace(ConfigurableEnvironment environment, String namespace) {
        ConfigurationPropertyName name = ConfigurationPropertyName.of(namespace);
        for (var source : ConfigurationPropertySources.get(environment)) {
            if (source.getConfigurationProperty(name) != null
                    || source.containsDescendantOf(name) == ConfigurationPropertyState.PRESENT) {
                throw new IllegalStateException(namespace + " configuration is unavailable during M0");
            }
        }
    }

    private static CredentialProperties requireOwnedCredentials(Binder binder, ConfigurableEnvironment environment, RuntimeRole role) {
        CredentialProperties credentials;
        try {
            credentials = binder.bindOrCreate("triage.credentials", CredentialProperties.class);
        } catch (BindException ignored) {
            throw new IllegalStateException("triage.credentials could not be bound");
        }
        for (RoleCredential credential : RoleCredential.values()) {
            credential.requireOwnership(credentials, environment, role);
        }
        if (!credentials.isGithubOauthPairComplete()) {
            throw new IllegalStateException("GitHub OAuth client ID and client secret must be supplied together");
        }
        if (role == RuntimeRole.API) {
            RoleCredential.WEBHOOK.requireWebhookSecret(credentials, environment);
            RoleCredential.OAUTH_ID.validateToken(credentials, environment);
            RoleCredential.OAUTH_SECRET.validateToken(credentials, environment);
        }
        return credentials;
    }

    private static void requireExplicitDatabase(Binder binder) {
        DataSourceProperties database;
        try {
            database = binder.bindOrCreate("spring.datasource", DataSourceProperties.class);
        } catch (BindException ignored) {
            throw new IllegalStateException("spring.datasource configuration could not be bound");
        }
        DatabaseConfiguration.requireExplicitConnection(database);
    }
}
