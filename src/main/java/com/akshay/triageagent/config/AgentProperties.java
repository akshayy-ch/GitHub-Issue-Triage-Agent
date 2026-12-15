package com.akshay.triageagent.config;

import java.math.BigDecimal;
import java.time.Duration;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.DecimalMax;
import org.hibernate.validator.constraints.time.DurationMax;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("triage.agent")
public record AgentProperties(
        @Min(1) @Max(6) @DefaultValue("6") int maxModelTurns,
        @Min(1) @Max(10) @DefaultValue("10") int maxToolCalls,
        @NotNull @DurationMin(millis = 1) @DurationMax(seconds = 60) @DefaultValue("60s") Duration runDeadline,
        @Min(1000) @Max(30000) @DefaultValue("30000") int maxInputTokens,
        @NotNull @DecimalMin("0.01") @DecimalMax("0.25") @DefaultValue("0.25") BigDecimal maxCostUsdPerRun,
        @NotBlank @Pattern(regexp = "v1") @DefaultValue("v1") String promptVersion,
        @Min(1) @Max(2048) @DefaultValue("2048") int maxOutputTokens,
        @Min(64) @Max(16384) @DefaultValue("16384") int maxToolBytes,
        @Min(64) @Max(4096) @DefaultValue("4096") int maxResultBytes,
        @DecimalMin("0") @DecimalMax("1") @DefaultValue("0.2") BigDecimal temperature,
        @jakarta.validation.constraints.NotEmpty
        @DefaultValue({"OWNER", "MEMBER", "COLLABORATOR"}) java.util.Set<Maintainer> maintainerAssociations
) {
    public enum Maintainer { OWNER, MEMBER, COLLABORATOR }

    @jakarta.validation.constraints.AssertTrue
    public boolean isResultBoundValid() {
        return maxResultBytes <= maxToolBytes;
    }
}
