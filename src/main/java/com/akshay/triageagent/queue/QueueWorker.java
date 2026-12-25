package com.akshay.triageagent.queue;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.TransactionException;

public final class QueueWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(QueueWorker.class);
    private final String owner = "worker-" + UUID.randomUUID();
    private final WorkerProperties settings;
    private final JobQueue queue;
    private final TriageProcessor processor;
    private final QueueMetrics metrics;
    private final long heartbeatMillis;
    private final ThreadPoolExecutor pool;
    private final ScheduledThreadPoolExecutor control = new ScheduledThreadPoolExecutor(3,
            Thread.ofPlatform().name("queue-control-", 0).factory());
    private final ScheduledThreadPoolExecutor beats;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final Set<JobContext> active = ConcurrentHashMap.newKeySet();
    private volatile boolean abandoned;
    private com.akshay.triageagent.observability.PollHealth polls = new com.akshay.triageagent.observability.PollHealth();

    @org.springframework.beans.factory.annotation.Autowired
    void pollHealth(com.akshay.triageagent.observability.PollHealth health) { polls = health; }

    QueueWorker(JobQueue queue, TriageProcessor processor, QueueMetrics metrics,
                WorkerProperties settings, long heartbeatMillis) {
        this.queue = queue;
        this.processor = processor;
        this.metrics = metrics;
        this.settings = settings;
        this.heartbeatMillis = heartbeatMillis;
        int slots = settings.concurrency();
        pool = new ThreadPoolExecutor(slots, slots, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().name("triage-job-", 0).factory());
        beats = new ScheduledThreadPoolExecutor(slots, Thread.ofPlatform().daemon().name("heartbeat-", 0).factory());
        beats.setRemoveOnCancelPolicy(true);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        LOG.info("Starting queue worker owner={} pid={}", owner, ProcessHandle.current().pid());
        control.scheduleWithFixedDelay(() -> scoped(Map.of(), () -> safely(queue::recover)), 0, settings.reaperSeconds(), TimeUnit.SECONDS);
        control.scheduleWithFixedDelay(() -> scoped(Map.of(), () -> safely(metrics::refresh)), 0, 30, TimeUnit.SECONDS);
        control.execute(this::poll);
    }

    private void poll() {
        scoped(Map.of(), () -> safely(this::dispatch));
        if (!stopping.get()) {
            control.schedule(this::poll, settings.pollMillis() + ThreadLocalRandom.current().nextInt(301),
                    TimeUnit.MILLISECONDS);
        }
    }

    boolean stopping() {
        return stopping.get();
    }

    void dispatch() {
        Map<String, String> caller = Map.of();
        for (int i = 0; i < settings.concurrency() && !stopping.get(); i++) {
            try {
                // No backlog. A rejected task has never touched the database.
                pool.execute(() -> scoped(caller, () -> safely(() -> {
                    if (!stopping.get()) {
                        var claim = queue.claim(owner, stopping::get);
                        polls.completed(0,claim.isPresent(),settings.concurrency());
                        if (claim.isPresent()) {
                            try { handle(claim.get()); }
                            finally { polls.released(0); }
                        }
                    }
                })));
            } catch (RejectedExecutionException fullOrClosed) {
                return;
            }
        }
    }

    private void handle(JobContext job) {
        active.add(job);
        try {
            if (abandoned) {
                return;
            }
            MDC.put("jobId", job.jobId().toString());
            MDC.put("attempt", Integer.toString(job.attempt()));
            if (job.issueNumber()!=null) MDC.put("issueNumber", String.valueOf(job.issueNumber()));
            if (job.cancellation().delivery!=null) MDC.put("deliveryId",job.cancellation().delivery);
            MDC.remove("runId");
            LOG.info("Claimed job={} lease={} owner={}", job.jobId(), job.leaseVersion(), owner);
            job.cancellation().context = MDC.getCopyOfContextMap();
            var pulse = beats.scheduleWithFixedDelay(() -> scoped(job.cancellation().context, () -> renew(job)),
                    heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
            try {
                Exception outcome = null;
                Runnable completion = null;
                try {
                    completion = processor.process(job);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (LostLeaseException lost) {
                    throw lost;
                } catch (Exception failure) {
                    outcome = failure;
                }
                finalizeClaim(job, outcome, completion);
            } finally {
                pulse.cancel(false);
            }
        } catch (LostLeaseException lost) {
            LOG.warn("Discarded result for lost lease job={}", job.jobId());
        } finally {
            active.remove(job);
        }
    }

    private void renew(JobContext job) {
        try {
            queue.heartbeat(job);
        } catch (RuntimeException uncertain) {
            job.cancellation().cancel();
            LOG.warn("Lease renewal failed job={}", job.jobId());
        }
    }

    void finalizeClaim(JobContext job, Exception outcome, Runnable completion) {
        for (int attempt = 0; attempt < 2; attempt++) {
            job.check();
            try {
                if (outcome == null) {
                    try {
                        completion.run();
                    } catch (com.akshay.triageagent.agent.RunLimit expired) {
                        outcome = expired;
                        queue.fail(job, expired);
                    }
                } else {
                    queue.fail(job, outcome);
                }
                LOG.info("Finalized job={} run={} success={}", job.jobId(), MDC.get("runId"), outcome == null);
                return;
            } catch (TransientDataAccessException | DataAccessResourceFailureException | TransactionException uncertain) {
                if (attempt == 1) {
                    LOG.warn("Uncertain finalization job={}, leaving to recovery", job.jobId());
                    return;
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    static void scoped(Map<String, String> context, Runnable work) {
        var previous = MDC.getCopyOfContextMap();
        try {
            MDC.setContextMap(context == null ? Map.of() : context);
            work.run();
        } finally {
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    private static void safely(Runnable operation) {
        try {
            operation.run();
        } catch (java.util.concurrent.CancellationException shutdown) {
            LOG.debug("Cancelled queue operation");
        } catch (RuntimeException failure) {
            LOG.warn("Queue operation failed, retrying on a later cycle");
        }
    }

    @Override
    @EventListener(ContextClosedEvent.class)
    public void close() {
        polls.stop();
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        control.shutdownNow();
        pool.shutdown();
        try {
            pool.awaitTermination(settings.drainSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            abandoned = true;
            active.forEach(job -> job.cancellation().cancel());
            pool.shutdownNow();
            beats.shutdownNow();
        }
    }
}
