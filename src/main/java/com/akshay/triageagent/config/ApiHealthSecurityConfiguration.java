package com.akshay.triageagent.config;

import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("api")
class ApiHealthSecurityConfiguration {
    @Bean
    SecurityFilterChain apiHealthSecurity(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(requests -> requests
                .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                        "/actuator/health/readiness").permitAll()
                .anyRequest().denyAll()).build();
    }

    @Bean
    FlywayMigrationStrategy apiMigrations() {
        return flyway -> {
            try {
                flyway.migrate();
            } catch (RuntimeException ignored) {
                // The driver's exception or migration diagnostics may have connection details.
                throw new IllegalStateException("API Flyway migration failed");
            }
        };
    }
}
