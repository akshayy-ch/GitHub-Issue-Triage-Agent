package com.akshay.triageagent.queue;

import java.util.List;
import com.akshay.triageagent.snapshot.RepositorySnapshotManager;

import com.akshay.triageagent.agent.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.GithubReader;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@Profile("worker")
@ConditionalOnProperty(name = "triage.worker.processor", havingValue = "gemini")
class GeminiConfiguration {
    @Bean
    Pricing pricing(Environment environment, GeminiProperties gemini) {
        if (!GeminiProperties.MODEL.equals(gemini.model())) throw new IllegalStateException("Unsupported Gemini model");
        return Binder.get(environment).bind("triage.pricing", Pricing.class)
                .orElseThrow(() -> new IllegalStateException("Explicit upper-bound pricing required"));
    }

    @Bean(destroyMethod = "close")
    GeminiTransport transport(CredentialProperties credentials, Pricing pricing) {
        return new GeminiTransport(credentials.geminiApiKey());
    }

    @Bean(initMethod="start",destroyMethod="close")
    RepositorySnapshotManager snapshots(GithubReader reader,
            RepositoryProperties repository,CredentialProperties credentials) {
        return new RepositorySnapshotManager(reader,
                new com.akshay.triageagent.github.GithubArchiveDownloader(repository,credentials.githubReadToken()));
    }

    @Bean
    GeminiProcessor geminiProcessor(JobQueue queue, JdbcTemplate jdbc, GithubReader github, GeminiTransport transport,
                                    AgentProperties limits, Pricing pricing, CredentialProperties credentials,
                                    RepositorySnapshotManager snapshots,
                                    Environment environment) {
        var redactor = new Redactor(credentials.githubReadToken(), credentials.geminiApiKey());
        var bots = Binder.get(environment).bind("triage.bot-logins", Bindable.listOf(String.class)).orElse(List.of());
        return new GeminiProcessor(queue, jdbc, github, new AgentLoop(transport, github, redactor),
                limits, pricing, redactor, bots,snapshots,
                Binder.get(environment).bind("triage.agent.exclusive-label-groups",Bindable.listOf(String.class))
                        .orElse(List.of()).stream().map(group -> java.util.Arrays.stream(group.split(","))
                                .map(String::strip).toList()).toList());
    }
}
