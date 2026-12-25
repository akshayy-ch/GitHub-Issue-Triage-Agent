package com.akshay.triageagent.queue;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public record JobContext(UUID jobId, UUID deliveryId, long leaseVersion, int attempt, int maxAttempts,
                         Integer issueNumber, String repository, Cancellation cancellation) {
    public static final class Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean();

        private Runnable listener;
        volatile String delivery;
        volatile java.util.Map<String,String> context = java.util.Map.of();
        public Cancellation() {}
        Cancellation(String external) { delivery = com.akshay.triageagent.observability.SafeLog.delivery(external); }

        public synchronized void register(Runnable action) {
            if (listener != null) throw new IllegalStateException("Cancellation already registered");
            if (cancelled.get()) throw new LostLeaseException();
            listener = action;
        }

        public synchronized void remove(Runnable action) {
            if (listener == action) listener = null;
        }

        public synchronized void cancel() {
            if (cancelled.compareAndSet(false, true) && listener != null) listener.run();
        }

        public boolean cancelled() {
            return cancelled.get();
        }
    }

    void started(UUID id) {
        org.slf4j.MDC.put("runId",id.toString());
        cancellation.context = org.slf4j.MDC.getCopyOfContextMap();
        org.slf4j.LoggerFactory.getLogger(JobContext.class).info("run_started");
    }

    public void check() {
        if (cancellation.cancelled() || Thread.currentThread().isInterrupted()) {
            throw new LostLeaseException();
        }
    }
}
