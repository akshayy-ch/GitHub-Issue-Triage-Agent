package com.akshay.triageagent.config;

import com.akshay.triageagent.webhook.HmacSignatureFilter;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfFilter;

@Configuration(proxyBeanMethods = false)
@Profile("api")
class ApiHealthSecurityConfiguration {
    @Bean
    SecurityFilterChain apiHealthSecurity(HttpSecurity http, CredentialProperties credentials) throws Exception {
        // Only the security chain owns this filter. A servlet Filter bean would also be auto-registered.
        return http.addFilterBefore(new HmacSignatureFilter(credentials.githubWebhookSecret()), CsrfFilter.class)
                .csrf(csrf -> csrf.ignoringRequestMatchers(HmacSignatureFilter.ENDPOINT))
                .authorizeHttpRequests(requests -> requests
                .requestMatchers(HmacSignatureFilter.ENDPOINT).permitAll()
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
