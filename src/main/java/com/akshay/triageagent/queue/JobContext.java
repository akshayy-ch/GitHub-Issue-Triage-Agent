package com.akshay.triageagent.queue;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public record JobContext(UUID jobId, UUID deliveryId, long leaseVersion, int attempt, int maxAttempts,
                         Integer issueNumber, Cancellation cancellation) {
    public static final class Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean();

        public void cancel() {
            cancelled.set(true);
        }

        public boolean cancelled() {
            return cancelled.get();
        }
    }

    void check() {
        if (cancellation.cancelled() || Thread.currentThread().isInterrupted()) {
            throw new LostLeaseException();
        }
    }
}
