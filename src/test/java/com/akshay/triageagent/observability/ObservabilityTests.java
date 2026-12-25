package com.akshay.triageagent.observability;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class ObservabilityTests {
    @Test void serializedCanariesCannotReachConsoleOrAttendedStream() {
        String token="ghp_synthetic_CANARY",id=UUID.randomUUID().toString();
        var event=new LoggingEvent();
        event.setLevel(Level.INFO);
        event.setLoggerName("com.akshay.triageagent.approval.ActionStore");
        event.setMessage("Authorization: Bearer "+token+"\nbody-canary prompt-canary model-canary review-canary");
        event.setThrowableProxy(new ch.qos.logback.classic.spi.ThrowableProxy(new IllegalStateException(token)));
        event.setMDCPropertyMap(Map.of("deliveryId",token,"jobId",id,"issueNumber","42","attempt","2",
                "runId",id,"proposalId",id,"executionId",id,"header",token));
        event.addKeyValuePair(new org.slf4j.event.KeyValuePair("request",token));
        for (var formatter:List.of(new SafeLog(),new SafeLog.Attended())) {
            var line=formatter.format(event);
            assertThat(line).doesNotContain("CANARY","canary","Bearer","Throwable","Exception").hasLineCount(1);
            var parsed=JsonMapper.builder().build().readTree(line);
            assertThat(parsed.path("issueNumber").asInt()).isEqualTo(42);
            assertThat(parsed.path("deliveryId").asString()).isEqualTo(SafeLog.delivery(token));
            for (String key:List.of("jobId","proposalId","runId","executionId")) assertThat(parsed.path(key).asString()).isEqualTo(id);
        }
    }

    @Test void attendedContract() {
        for (String reason:List.of("FATAL","OUTCOME_UNKNOWN","RETRYABLE","CONFLICT")) {
            var event=new LoggingEvent();
            String logger="com.akshay.triageagent.approval.ActionStore";
            String line="event=outcome execution="+UUID.randomUUID()+" status=DEAD_LETTER reason="+reason+" retry=false refunded=false";
            event.setLoggerName(logger);
            event.setLevel(Level.INFO);
            event.setMessage(line);
            assertThat(new SafeLog.Attended().format(event)).isEqualTo("M8|INFO|"+logger+"|"+line+"\n");
        }
    }

    @Test void reuseRestoresContextAfterFailure() throws Exception {
        try (var pool=Executors.newSingleThreadExecutor()) {
            pool.submit(() -> MDC.put("outer","original")).get();
            var task=pool.submit(() -> {
                try (var scope=new Correlation(Map.of("issueNumber","3"))) {
                    assertThat(MDC.get("outer")).isNull();
                    throw new IllegalStateException();
                }
            });
            assertThatThrownBy(task::get).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(pool.submit(MDC::getCopyOfContextMap).get()).containsOnly(entry("outer","original"));
        }
    }

    @Test void failedProbeIsSingleFlightAndExpires() throws Exception {
        var cached=new ReadCredentialHealth();
        var attempts=new AtomicInteger();
        var now=new AtomicLong();
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var results=new ArrayList<Future<String>>();
            for (int i=0;i<20;i++) results.add(pool.submit(() -> cached.check(() -> {
                attempts.incrementAndGet(); throw new IllegalStateException();
            },now::get)));
            for (var result:results) assertThat(result.get()).isEqualTo("unavailable");
        }
        assertThat(attempts).hasValue(1);
        now.set(TimeUnit.MINUTES.toNanos(5)-1);
        assertThat(cached.check(()->0,now::get)).isEqualTo("unavailable");
        now.incrementAndGet();
        assertThat(cached.check(()->0,now::get)).isEqualTo("healthy");
    }

    @Test void independentPollingLanes() {
        var lanes=new PollHealth();
        assertThat(lanes.status(1,System.nanoTime())).isEqualTo("starting");
        lanes.completed(0,true,1);
        lanes.completed(1,false,1);
        long now=System.nanoTime();
        assertThat(lanes.status(0,now)).isEqualTo("saturated");
        assertThat(lanes.status(1,now)).isEqualTo("idle");
        assertThat(lanes.status(1,now+PollHealth.DEADLINE)).isEqualTo("stalled");
        assertThat(lanes.status(0,now+PollHealth.BUSY_LIMIT)).isEqualTo("stalled");
        lanes.stop();
        assertThat(lanes.status(0,now)).isEqualTo("stopping");
    }

    @Test void boundariesAndRecovery() {
        var values=new HashMap<>(Map.of("age",600d,"dead",0d,"review",259200d,"model",0.2));
        var snapshot=new OperationsMetrics.Snapshot(values,new BigDecimal("0.320001"),System.nanoTime());
        assertThat(AlertEvaluator.conditions(snapshot,new BigDecimal("0.320001"),false).values()).containsOnly(false);
        values.replaceAll((key,value)->value+1);
        values.put("job.DEAD_LETTER",1d);
        assertThat(AlertEvaluator.conditions(snapshot,new BigDecimal("0.32"),true).values()).containsOnly(true);
        assertThat(AlertEvaluator.transition(false,true,false,true)).isEqualTo("opening");
        assertThat(AlertEvaluator.transition(true,true,false,true)).isNull();
        assertThat(AlertEvaluator.transition(true,true,true,true)).isEqualTo("reminder");
        assertThat(AlertEvaluator.transition(true,true,false,null)).isEqualTo("unavailable");
        assertThat(AlertEvaluator.transition(true,false,false,null)).isNull();
        assertThat(AlertEvaluator.transition(true,false,false,false)).isEqualTo("recovery");
    }
}
