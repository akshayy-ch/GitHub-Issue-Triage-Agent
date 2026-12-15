package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.math.RoundingMode;

import com.akshay.triageagent.config.GeminiProperties;

public record Pricing(String version, String model, String categories, BigDecimal usdPerMillion, boolean syntheticOnly) {
    public Pricing {
        if (version == null || !version.matches("[A-Za-z0-9._-]{1,64}") || !GeminiProperties.MODEL.equals(model)
                || !"ALL_TOKENS_UPPER_BOUND_V1".equals(categories) || !syntheticOnly || usdPerMillion == null
                || usdPerMillion.signum() <= 0 || usdPerMillion.scale() > 6
                || usdPerMillion.compareTo(BigDecimal.valueOf(999999)) > 0) {
            throw new IllegalArgumentException("Missing approved synthetic-only upper-bound pricing");
        }
    }

    BigDecimal charge(long tokens) {
        return usdPerMillion.multiply(BigDecimal.valueOf(tokens)).movePointLeft(6).setScale(6, RoundingMode.CEILING);
    }
}
