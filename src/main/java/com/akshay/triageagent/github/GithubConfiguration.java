package com.akshay.triageagent.github;

import java.time.Clock;
import java.time.Duration;

import com.akshay.triageagent.config.CredentialProperties;
import com.akshay.triageagent.config.RepositoryProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
class GithubConfiguration {
    @Bean
    @Profile({"api", "worker"})
    GithubReader githubReader(RepositoryProperties repository, CredentialProperties credentials,
            com.akshay.triageagent.observability.QuotaSnapshot quota) {
        return new GithubReader(client(repository, credentials.githubReadToken()).observe(quota));
    }

    @Bean
    @Profile("executor")
    @ConditionalOnProperty(name = "triage.github.writer-active", havingValue = "true")
    GithubWriter githubWriter(RepositoryProperties repository, CredentialProperties credentials,
            com.akshay.triageagent.observability.QuotaSnapshot quota) {
        return new GithubWriter(client(repository, credentials.githubExecutionToken()).observe(quota));
    }

    private GithubHttp client(RepositoryProperties repository, String token) {
        return new GithubHttp("https://api.github.com", repository, token, Clock.systemUTC(), Duration.ofSeconds(15));
    }
}
