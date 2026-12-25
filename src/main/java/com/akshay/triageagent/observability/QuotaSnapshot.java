package com.akshay.triageagent.observability;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public final class QuotaSnapshot {
    record Sample(long remaining,long at) {}
    final Map<String,Sample> pending = new ConcurrentHashMap<>();
    public void observe(String resource,long remaining) {
        String bucket = "core".equals(resource) ? "core" : "search".equals(resource) ? "search" : "other";
        pending.put(bucket,new Sample(remaining,System.nanoTime()));
    }
}
