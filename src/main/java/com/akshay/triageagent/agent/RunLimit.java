package com.akshay.triageagent.agent;

import com.akshay.triageagent.queue.FatalException;

public final class RunLimit extends FatalException {
    public enum Reason { DEADLINE, TOOL_CAP, TURN_CAP, BUDGET }
    private final Reason reason;
    private final boolean integrity;
    public RunLimit(Reason reason) { this(reason,false); }
    RunLimit(Reason reason,boolean integrity) { this.reason = reason; this.integrity=integrity; }
    public boolean integrityFailure() { return integrity; }
    public String reason() { return reason.name(); }
}
