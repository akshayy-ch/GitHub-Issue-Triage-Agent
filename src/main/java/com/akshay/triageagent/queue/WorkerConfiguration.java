package com.akshay.triageagent.queue;

import com.akshay.triageagent.config.QueueProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@ConditionalOnBooleanProperty(name = "triage.worker.enabled", matchIfMissing = true)
class WorkerConfiguration {
    @Bean
    JobQueue jobQueue(JdbcTemplate jdbc, PlatformTransactionManager manager, QueueProperties queue,
                      WorkerProperties worker) {
        return new JobQueue(jdbc, manager, queue, worker);
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "triage.worker.processor", havingValue = "fake", matchIfMissing = true)
    FakeProcessor fakeProcessor(JobQueue queue, WorkerProperties worker) {
        return new FakeProcessor(queue, worker);
    }

    @Bean
    QueueMetrics queueMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        return new QueueMetrics(jdbc, registry);
    }

    @Bean
    QueueWorker queueWorker(JobQueue jobs, TriageProcessor processor, QueueMetrics metrics,
                            WorkerProperties settings, QueueProperties queue) {
        return new QueueWorker(jobs, processor, metrics, settings, queue.heartbeatInterval().toMillis());
    }
}
