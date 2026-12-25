package com.akshay.triageagent.observability;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

@Component
public final class PollHealth {
    public static final long DEADLINE = Duration.ofSeconds(30).toNanos();
    static final long BUSY_LIMIT = Duration.ofMinutes(3).toNanos();
    private static final class Lane {
        volatile long completed;
        volatile long busySince;
        final AtomicInteger active = new AtomicInteger();
        volatile int capacity = 1;
    }
    private final ConcurrentHashMap<Integer,Lane> lanes = new ConcurrentHashMap<>();
    private final long started = System.nanoTime();
    private volatile boolean stopping;

    public void completed(int id,boolean busy,int capacity) {
        var lane = lanes.computeIfAbsent(id,k -> new Lane());
        long now = System.nanoTime();
        lane.capacity = capacity;
        lane.completed = now;
        if (busy && lane.active.incrementAndGet()>=capacity) lane.busySince = now;
    }

    public void released(int id) { lanes.get(id).active.decrementAndGet(); }
    public void stop() { stopping = true; }
    String status(int id,long now) {
        if (stopping) return "stopping";
        var lane = lanes.get(id);
        if (lane==null) return now-started<DEADLINE ? "starting" : "stalled";
        if (lane.active.get()>=lane.capacity)
            return now-lane.busySince<BUSY_LIMIT ? "saturated" : "stalled";
        return now-lane.completed<DEADLINE ? "idle" : "stalled";
    }
}
