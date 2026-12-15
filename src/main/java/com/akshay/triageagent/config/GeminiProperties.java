package com.akshay.triageagent.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.gemini")
public record GeminiProperties(@NotBlank @DefaultValue(GeminiProperties.MODEL) String model) {
    public static final String MODEL = "gemini-3.5-flash-lite";
}
