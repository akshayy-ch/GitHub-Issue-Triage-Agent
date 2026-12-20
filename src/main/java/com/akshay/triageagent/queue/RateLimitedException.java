package com.akshay.triageagent.queue;

import java.time.Instant;
import java.util.Objects;

public final class RateLimitedException extends RuntimeException {
    private final Instant retryAt;

    private final boolean unguided;

    public static RateLimitedException withoutGuidance(Instant now) {
        return new RateLimitedException(now.plusSeconds(60), true);
    }

    public RateLimitedException(Instant retryAt) {
        this(retryAt, false);
    }

    private RateLimitedException(Instant retryAt, boolean unguided) {
        this.unguided = unguided;
        this.retryAt = Objects.requireNonNull(retryAt);
        if (retryAt.isBefore(Instant.EPOCH) || retryAt.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
            throw new IllegalArgumentException("Invalid throttle timestamp");
        }
    }

    public boolean unguided() {
        return unguided;
    }

    public Instant retryAt() {
        return retryAt;
    }
}
