package com.akshay.triageagent.queue;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerTests {
    @Test void renewalsSeeTheCommittedRunAndNoCallerContext() throws Exception {
        var queue=mock(JobQueue.class);
        var delivery=UUID.randomUUID().toString();
        var job=new JobContext(UUID.randomUUID(),UUID.randomUUID(),1,1,4,42,"fixture/test",new JobContext.Cancellation(delivery));
        when(queue.claim(anyString(),any())).thenReturn(Optional.of(job));
        var observed=new java.util.concurrent.CompletableFuture<Map<String,String>>();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (MDC.get("runId")!=null) observed.complete(MDC.getCopyOfContextMap());
            return null;
        }).when(queue).heartbeat(job);
        var settings=new WorkerProperties(true,1,100,60,5,12,1,WorkerProperties.Outcome.SUCCESS);
        UUID run=UUID.randomUUID();
        try (var worker=new QueueWorker(queue,ctx -> {
            ctx.started(run);
            observed.get(4,java.util.concurrent.TimeUnit.SECONDS);
            return () -> {};
        },mock(QueueMetrics.class),settings,20)) {
            QueueWorker.scoped(Map.of("proposalId",UUID.randomUUID().toString()),worker::dispatch);
            assertThat(observed.get(5,java.util.concurrent.TimeUnit.SECONDS)).containsExactlyInAnyOrderEntriesOf(
                    Map.of("jobId",job.jobId().toString(),"deliveryId",delivery,"runId",run.toString(),
                            "attempt","1","issueNumber","42"));
        }
    }

    @Test
    void restoresMdcAfterProcessingFailure() {
        var initial = MDC.getCopyOfContextMap();
        try {
            MDC.put("request", "outer");
            assertThatThrownBy(() -> QueueWorker.scoped(Map.of("jobId", "fixture"), () -> {
                assertThat(MDC.get("request")).isNull();
                assertThat(MDC.get("jobId")).isEqualTo("fixture");
                MDC.put("runId", "inner");
                throw new FatalException();
            })).isInstanceOf(FatalException.class);
            assertThat(MDC.get("request")).isEqualTo("outer");
            assertThat(MDC.get("runId")).isNull();
            assertThat(MDC.get("jobId")).isNull();
        } finally {
            MDC.setContextMap(initial == null ? Map.of() : initial);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void transientFinalizationRetriesOnlyDatabaseWork(boolean failed) throws Exception {
        var queue = mock(JobQueue.class);
        var job = new JobContext(UUID.randomUUID(), UUID.randomUUID(), 1, 1, 4, 7, "fixture/test", new JobContext.Cancellation());
        when(queue.claim(anyString(), any())).thenReturn(Optional.of(job));
        var outage = new org.springframework.dao.DataAccessResourceFailureException("fixture");
        if (failed) {
            doThrow(outage).doNothing().when(queue).fail(eq(job), any());
        } else {
            doThrow(outage).doNothing().when(queue).complete(eq(job), any());
        }
        var settings = new WorkerProperties(true, 1, 100, 60, 5, 12, 1, WorkerProperties.Outcome.SUCCESS);
        var calls = new AtomicInteger();
        var started = new java.util.concurrent.CountDownLatch(1);
        try (var worker = new QueueWorker(queue, ctx -> {
            calls.incrementAndGet();
            started.countDown();
            if (failed) {
                throw new RetryableException();
            }
            return () -> queue.complete(ctx, () -> {});
        }, mock(QueueMetrics.class), settings, 30000)) {
            worker.dispatch();
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
        assertThat(calls.get()).isOne();
        if (failed) {
            verify(queue, times(2)).fail(eq(job), any());
        } else {
            verify(queue, times(2)).complete(eq(job), any());
        }
    }

    @Test
    void invalidLimitsCannotEnableUnboundedWork() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var invalid = new WorkerProperties(true, 0, 0, 0, 61, 0, -1, null);
            assertThat(factory.getValidator().validate(invalid)).hasSize(7);
        }
        assertThatThrownBy(() -> new RateLimitedException(Instant.MAX)).isInstanceOf(IllegalArgumentException.class);
    }
}
