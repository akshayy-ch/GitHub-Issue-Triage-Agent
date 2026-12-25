package com.akshay.triageagent.observability;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import com.akshay.triageagent.github.GithubFailure;
import com.akshay.triageagent.queue.RateLimitedException;

final class ReadCredentialHealth {
    private String state;
    private long checked;

    synchronized String check(LongSupplier probe,LongSupplier clock) {
        if (state!=null && clock.getAsLong()-checked<TimeUnit.MINUTES.toNanos(5)) return state;
        try { state = probe.getAsLong()>=0 ? "healthy" : "unavailable"; }
        catch (GithubFailure failure) {
            state = failure.status()==401 || failure.status()==403 ? "invalid" : "unavailable";
        } catch (RateLimitedException limited) { state = "throttled"; }
        catch (RuntimeException failed) { state = "unavailable"; }
        checked = clock.getAsLong();
        return state;
    }
}
