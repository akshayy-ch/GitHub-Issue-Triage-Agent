package com.akshay.triageagent.approval;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;

@Component
@Profile("api")
public final class Reviewers {
    public record Reviewer(long id, String login) {}

    private static final SimpleGrantedAuthority ROLE = new SimpleGrantedAuthority("ROLE_REVIEWER");
    private final Set<Long> allowed = new HashSet<>();

    public Reviewers(@Value("${triage.reviewers}") String ids) {
        for (String id : ids.split(",", -1)) {
            if (!id.matches("[1-9][0-9]{0,18}") || !allowed.add(Long.parseLong(id))) {
                throw new IllegalArgumentException("Invalid reviewer configuration");
            }
        }
    }

    private Reviewer identify(OAuth2User user) {
        Object id = user.getAttributes().get("id");
        if ((id instanceof Long || id instanceof Integer) && allowed.contains(((Number) id).longValue())
                && user.getAttributes().get("login") instanceof String login
                && login.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,38}")) {
            return new Reviewer(((Number) id).longValue(), login);
        }
        throw new AccessDeniedException("Reviewer required");
    }

    public OAuth2User authorize(OAuth2User user) {
        try {
            var reviewer = identify(user);
            return new DefaultOAuth2User(Set.of(ROLE), Map.of("id", reviewer.id(), "login", reviewer.login()), "id");
        } catch (AccessDeniedException rejected) {
            throw new OAuth2AuthenticationException("access_denied");
        }
    }

    Reviewer current() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof OAuth2AuthenticationToken token && token.isAuthenticated()
                && "github".equals(token.getAuthorizedClientRegistrationId()) && token.getAuthorities().contains(ROLE)) {
            return identify(token.getPrincipal());
        }
        throw new AccessDeniedException("Reviewer required");
    }
}
