package com.akshay.triageagent.config;

import java.util.List;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("api")
class ManagementSecurityConfiguration {
    @Bean
    io.micrometer.core.instrument.config.MeterFilter restrictTags() {
        return io.micrometer.core.instrument.config.MeterFilter.deny(id -> id.getTags().stream().anyMatch(tag ->
                switch (tag.getKey().toLowerCase(java.util.Locale.ROOT)) {
                    case "uri","url","user","username","repository","exception","client.name",
                         "error","path","http.url","http.route","user.name" -> true;
                    default -> false;
                }));
    }

    @Bean
    @Order(1)
    SecurityFilterChain management(HttpSecurity http, Environment env, CredentialProperties credentials) {
        int port = env.getRequiredProperty("management.server.port", Integer.class);
        var source = ((org.springframework.core.env.ConfigurableEnvironment) env).getPropertySources().get("systemEnvironment");
        String password = source == null ? null : (String) source.getProperty("TRIAGE_OPERATOR_PASSWORD");
        if (password != null && (password.isBlank() || password.length() < 16 || password.length() > 256
                || password.equals(credentials.githubReadToken()) || password.equals(credentials.githubWebhookSecret())
                || password.equals(credentials.githubOauthClientId()) || password.equals(credentials.githubOauthClientSecret())
                || password.equals(env.getProperty("spring.datasource.password"))))
            throw new IllegalStateException("Independent operator password required");
        var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        String digest = password == null ? null : encoder.encode(password);
        return http.securityMatcher(request -> request.getLocalPort() == port)
                .authenticationManager(auth -> {
                    if (digest == null || !"operator".equals(auth.getName())
                            || !(auth.getCredentials() instanceof String supplied) || supplied.length() > 256
                            || !encoder.matches(supplied, digest)) throw new BadCredentialsException("Unauthorized");
                    return UsernamePasswordAuthenticationToken.authenticated("operator", null,
                            List.of(new SimpleGrantedAuthority("METRICS_READ")));
                })
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .httpBasic(b -> b.authenticationEntryPoint((req,res,ex) -> {
                    res.setHeader("WWW-Authenticate","Basic realm=\"operations\"");
                    res.setStatus(401);
                }))
                .exceptionHandling(e -> e.authenticationEntryPoint((req,res,ex) -> res.setStatus(
                        req.getRequestURI().startsWith("/actuator/metrics") ? 401 : 403)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/metrics", "/actuator/metrics/*")
                                .hasAuthority("METRICS_READ")
                        .anyRequest().denyAll()).build();
    }
}
