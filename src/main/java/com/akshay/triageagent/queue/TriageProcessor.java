package com.akshay.triageagent.queue;

@FunctionalInterface
public interface TriageProcessor {
    void process(JobContext job) throws Exception;
}
