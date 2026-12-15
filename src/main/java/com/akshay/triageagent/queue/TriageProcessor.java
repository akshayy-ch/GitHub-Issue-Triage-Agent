package com.akshay.triageagent.queue;

@FunctionalInterface
public interface TriageProcessor {
    // Return database-only finalization so a transient commit failure never replays external work.
    Runnable process(JobContext job) throws Exception;
}
