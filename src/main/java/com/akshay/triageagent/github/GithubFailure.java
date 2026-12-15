package com.akshay.triageagent.github;

import com.akshay.triageagent.queue.FatalException;

public final class GithubFailure extends FatalException {
    private final int status;

    GithubFailure(int status) {
        this.status = status;
    }

    public int status() {
        return status;
    }

    public boolean resourceUnavailable() {
        return status == 404 || status == 410;
    }

    @Override
    public String getMessage() {
        return "GitHub HTTP " + status;
    }
}
