package com.akshay.triageagent.agent;

import com.akshay.triageagent.queue.FatalException;

/** Sanitized provider failures. Never eligible for model repair. */
public final class ProviderFailure extends FatalException {
    public enum Kind { PROVIDER_PROTOCOL, PROVIDER_REFUSAL, UNSUPPORTED_FINISH, PROVIDER_AUTH }
    private final Kind kind;

    ProviderFailure(Kind kind) { this.kind = kind; }
    public Kind kind() { return kind; }
}
