package com.akshay.triageagent.queue;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Profile;
import org.springframework.validation.annotation.Validated;

@Profile("worker")
@Validated
@ConfigurationProperties("triage.worker")
public record WorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("2") @Min(1) @Max(32) int concurrency,
        @DefaultValue("2000") @Min(50) @Max(29000) int pollMillis,
        @DefaultValue("60") @Min(1) @Max(600) int reaperSeconds,
        @DefaultValue("60") @Min(1) @Max(60) int drainSeconds,
        @DefaultValue("12") @Min(1) int throttleClaimLimit,
        @DefaultValue("1000") @Min(0) @Max(3600000) int fakeMillis,
        @DefaultValue("SUCCESS") @NotNull Outcome fakeOutcome) {
    enum Outcome { SUCCESS, RETRYABLE, FATAL, THROTTLED }
}
