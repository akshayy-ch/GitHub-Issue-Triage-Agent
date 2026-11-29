package com.akshay.triageagent.config;

import java.time.Duration;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.queue")
public record QueueProperties(
        @Min(1) @DefaultValue("4") int maxAttempts,
        @NotNull @DurationMin(nanos = 1) @DefaultValue("5m") Duration leaseDuration,
        @NotNull @DurationMin(nanos = 1) @DefaultValue("30s") Duration heartbeatInterval
) {
    @AssertTrue(message = "heartbeat interval must be shorter than the lease duration")
    public boolean isHeartbeatShorterThanLease() {
        return heartbeatInterval == null || leaseDuration == null
                || heartbeatInterval.compareTo(leaseDuration) < 0;
    }
}
