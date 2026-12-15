package com.akshay.triageagent.queue;

import java.time.Instant;

import org.slf4j.MDC;

record FakeProcessor(JobQueue queue, WorkerProperties settings) implements TriageProcessor {
    @Override
    public Runnable process(JobContext job) throws InterruptedException {
        job.check();
        if (job.issueNumber() == null) {
            throw new FatalException();
        }
        MDC.put("runId", queue.startRun(job).toString());
        for (int left = settings.fakeMillis(); left > 0; left -= 100) {
            job.check();
            Thread.sleep(Math.min(left, 100));
        }
        job.check();
        switch (settings.fakeOutcome()) {
            case SUCCESS -> { }
            case FATAL -> throw new FatalException();
            case RETRYABLE -> throw new RetryableException();
            // Use the database-enforced minimum delay for the synthetic throttle.
            case THROTTLED -> throw new RateLimitedException(Instant.EPOCH);
        }
        return () -> queue.complete(job, () -> {});
    }
}
