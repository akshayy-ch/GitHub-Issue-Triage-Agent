package com.akshay.triageagent.config;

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
        requireOwnedCredentials(binder, environment, role);
        requireExplicitDatabase(binder);

        environment.addActiveProfile(roleProfile);
        environment.getPropertySources().addFirst(new MapPropertySource("triageRuntimeBoundaries", Map.of(
                "spring.main.web-application-type", role == RuntimeRole.API ? "servlet" : "none",
                "spring.ai.model.chat", "none",
                "spring.flyway.enabled", role == RuntimeRole.API,
                "management.endpoints.web.exposure.include", "health",
                "management.endpoint.env.access", "none",
                "management.endpoint.configprops.access", "none"
        )));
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

    private static void requireOwnedCredentials(Binder binder, ConfigurableEnvironment environment, RuntimeRole role) {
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
