package com.akshay.triageagent.agent;

import com.akshay.triageagent.queue.FatalException;

public final class RunLimit extends FatalException {
    public enum Reason { DEADLINE, TOOL_CAP, TURN_CAP, BUDGET }
    private final Reason reason;
    public RunLimit(Reason reason) { this.reason = reason; }
    public String reason() { return reason.name(); }
}
