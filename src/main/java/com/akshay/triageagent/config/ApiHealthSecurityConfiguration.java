package com.akshay.triageagent.config;

import java.net.URI;

import com.akshay.triageagent.approval.Reviewers;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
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
    ClientRegistrationRepository registrations(CredentialProperties credentials,
            @Value("${triage.review-origin}") URI origin) {
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null
                || !origin.getPath().isEmpty() || origin.getQuery() != null || origin.getFragment() != null) {
            throw new IllegalArgumentException("HTTPS review origin required");
        }
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("github")
                .clientName("GitHub").clientId(credentials.githubOauthClientId())
                .clientSecret(credentials.githubOauthClientSecret())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .redirectUri(origin + "/login/oauth2/code/github").scope("read:user")
                .authorizationUri("https://github.com/login/oauth/authorize")
                .tokenUri("https://github.com/login/oauth/access_token")
                .userInfoUri("https://api.github.com/user").userNameAttributeName("id").build());
    }

    // The access token is needed only during user-info retrieval.
    private static final class DiscardClients implements OAuth2AuthorizedClientRepository {
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String id, Authentication auth,
                HttpServletRequest request) { return null; }
        public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication auth,
                HttpServletRequest request, HttpServletResponse response) {}
        public void removeAuthorizedClient(String id, Authentication auth,
                HttpServletRequest request, HttpServletResponse response) {}
    }

    @Bean
    SecurityFilterChain apiHealthSecurity(HttpSecurity http, CredentialProperties credentials, Reviewers reviewers) throws Exception {
        // Only the security chain owns this filter. A servlet Filter bean would also be auto-registered.
        return http.addFilterBefore(new HmacSignatureFilter(credentials.githubWebhookSecret()), CsrfFilter.class)
                .csrf(csrf -> csrf.ignoringRequestMatchers(HmacSignatureFilter.ENDPOINT))
                .headers(h -> h.contentSecurityPolicy(p -> p.policyDirectives(
                        "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")))
                .requestCache(c -> c.disable())
                .sessionManagement(s -> s.sessionFixation(f -> f.changeSessionId()))
                .oauth2Login(o -> o.loginPage("/oauth2/authorization/github")
                        .authorizedClientRepository(new DiscardClients())
                        .userInfoEndpoint(u -> u.userService(request -> {
                            try {
                                return reviewers.authorize(new DefaultOAuth2UserService().loadUser(request));
                            } catch (IllegalArgumentException invalidIdentity) {
                                throw new OAuth2AuthenticationException("access_denied");
                            }
                        }))
                        .defaultSuccessUrl("/approvals", true)
                        .failureHandler((req, res, ex) -> res.sendRedirect("/review-denied")))
                .exceptionHandling(e -> e.authenticationEntryPoint((req, res, ex) -> {
                    if (req.getRequestURI().startsWith("/approvals") && "GET".equals(req.getMethod())) {
                        res.sendRedirect("/oauth2/authorization/github");
                    } else res.setStatus(403);
                }))
                .logout(l -> l.logoutRequestMatcher(PathPatternRequestMatcher.withDefaults()
                        .matcher(HttpMethod.POST, "/logout")).logoutSuccessUrl("/review-denied"))
                .authorizeHttpRequests(requests -> requests
                .requestMatchers(HmacSignatureFilter.ENDPOINT).permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                        "/actuator/health/readiness").permitAll()
                .requestMatchers(HttpMethod.GET, "/review-denied", "/review.css",
                        "/oauth2/authorization/github", "/login/oauth2/code/github").permitAll()
                .requestMatchers(HttpMethod.POST, "/executions/*/retry", "/executions/*/reconcile").hasRole("REVIEWER")
                .requestMatchers("/approvals", "/approvals/**").hasRole("REVIEWER")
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
