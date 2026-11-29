package com.akshay.triageagent.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.github.repository")
public record RepositoryProperties(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?") String owner,
        @NotBlank @Pattern(regexp = "(?!\\.{1,2}$)[A-Za-z0-9_.-]+") String name
) {
    public String fullName() {
        return owner + "/" + name;
    }
}
