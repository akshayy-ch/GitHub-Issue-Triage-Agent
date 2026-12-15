package com.akshay.triageagent.queue;

import java.time.Instant;
import java.util.Objects;

public final class RateLimitedException extends RuntimeException {
    private final Instant retryAt;

    public RateLimitedException(Instant retryAt) {
        this.retryAt = Objects.requireNonNull(retryAt);
        if (retryAt.isBefore(Instant.EPOCH) || retryAt.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
            throw new IllegalArgumentException("Invalid throttle timestamp");
        }
    }

    Instant retryAt() {
        return retryAt;
    }
}
