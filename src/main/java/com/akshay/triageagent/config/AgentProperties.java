package com.akshay.triageagent.config;

import java.math.BigDecimal;
import java.time.Duration;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.agent")
public record AgentProperties(
        @Min(1) @DefaultValue("6") int maxModelTurns,
        @Min(1) @DefaultValue("10") int maxToolCalls,
        @NotNull @DurationMin(nanos = 1) @DefaultValue("60s") Duration runDeadline,
        @Min(1000) @DefaultValue("30000") int maxInputTokens,
        @NotNull @DecimalMin("0.01") @DefaultValue("0.25") BigDecimal maxCostUsdPerRun,
        @NotBlank @DefaultValue("v1") String promptVersion
) {
}
