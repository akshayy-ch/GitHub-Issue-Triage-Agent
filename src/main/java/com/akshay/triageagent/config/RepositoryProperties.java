package com.akshay.triageagent.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.github.repository")
public record RepositoryProperties(
        @NotBlank @Size(max = 39) @Pattern(regexp = RepositoryProperties.OWNER) String owner,
        @NotBlank @Size(max = 100) @Pattern(regexp = RepositoryProperties.NAME) String name
) {
    private static final String OWNER = "[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?";
    private static final String NAME = "(?!\\.{1,2}$)[A-Za-z0-9_.-]+";

    public static boolean validFullName(String value) {
        int slash = value.indexOf('/');
        return slash > 0 && slash <= 39 && value.length() - slash - 1 <= 100
                && value.substring(0, slash).matches(OWNER) && value.substring(slash + 1).matches(NAME);
    }

    public String fullName() {
        return owner + "/" + name;
    }
}
