package com.akshay.triageagent.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.gemini")
public record GeminiProperties(@NotBlank @DefaultValue("gemini-3.8-flash") String model) {
}
