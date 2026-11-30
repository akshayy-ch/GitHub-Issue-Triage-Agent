package com.akshay.triageagent.config;

import java.time.Duration;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.startup")
public record StartupProperties(
        @NotNull @DurationMin(nanos = 1) @DefaultValue("60s") Duration databaseTimeout,
        @NotNull @DurationMin(nanos = 1) @DefaultValue("2s") Duration retryInterval
) {
    @AssertTrue(message = "retry interval must be shorter than the database timeout")
    public boolean isRetryIntervalShorterThanTimeout() {
        return retryInterval == null || databaseTimeout == null || retryInterval.compareTo(databaseTimeout) < 0;
    }
}
