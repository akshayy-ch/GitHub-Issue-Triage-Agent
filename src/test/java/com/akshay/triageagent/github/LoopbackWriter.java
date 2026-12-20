package com.akshay.triageagent.github;

import java.time.Clock;
import java.time.Duration;

import com.akshay.triageagent.config.RepositoryProperties;

public final class LoopbackWriter {
    private LoopbackWriter() {}

    public static GithubWriter create(int port, RepositoryProperties repo) {
        return new GithubWriter(new GithubHttp("http://127.0.0.1:"+port, repo, "synthetic-executor",
                Clock.systemUTC(), Duration.ofSeconds(3)));
    }
}
