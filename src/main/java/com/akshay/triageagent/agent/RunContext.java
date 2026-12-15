package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.akshay.triageagent.config.AgentProperties;
import com.akshay.triageagent.queue.JobContext;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import org.springframework.ai.chat.model.ChatResponse;

import static com.akshay.triageagent.agent.RunJournal.*;
import static com.akshay.triageagent.agent.RunLimit.Reason.*;

public final class RunContext {
    public final UUID runId;
    public final JobContext job;
    final AgentProperties limits;
    final Pricing pricing;
    final RunJournal journal;
    final Set<Integer> evidence = new HashSet<>();
    private final long started = System.nanoTime();
    private int turns, steps, input, output, resultBytes;
    private long observedInput, observedOutput;
    private BigDecimal spent = BigDecimal.ZERO;
    private String termination;

    public RunContext(UUID runId, JobContext job, AgentProperties limits, Pricing pricing, RunJournal journal) {
        this.runId = runId;
        this.job = job;
        this.limits = limits;
        this.pricing = pricing;
        this.journal = journal;
    }

    public long elapsed() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }

    long remaining() { return limits.runDeadline().toNanos() - (System.nanoTime() - started); }

    public void check() {
        job.check();
        if (remaining() <= 0) throw stop(DEADLINE);
    }

    RunLimit stop(RunLimit.Reason reason) {
        termination = reason.name();
        return new RunLimit(reason);
    }

    public void completed() {
        check();
        termination = "COMPLETED";
    }

    int reserveTool() {
        check();
        if (steps >= limits.maxToolCalls() || availableBytes() < 64) throw stop(TOOL_CAP);
        return ++steps;
    }

    int availableBytes() {
        return Math.min(limits.maxResultBytes(), limits.maxToolBytes() - resultBytes);
    }

    void addBytes(String result) {
        int size = Json.bytes(result);
        if (size > availableBytes()) throw stop(TOOL_CAP);
        resultBytes += size;
    }

    boolean lastSlot() { return turns + 1 == limits.maxModelTurns(); }

    Reservation reserve(long serializedEstimate) {
        check();
        if (turns >= limits.maxModelTurns()) throw stop(TURN_CAP);
        // One token per serialized UTF-8 byte, plus 25% and fixed envelope allowance.
        long next = serializedEstimate + (serializedEstimate + 3) / 4 + 512;
        if (next > limits.maxInputTokens() || next + input > limits.maxInputTokens()) throw stop(BUDGET);
        int out = 2 * limits.maxOutputTokens();
        BigDecimal cost = pricing.charge(next + out);
        if (spent.add(cost).compareTo(limits.maxCostUsdPerRun()) > 0) throw stop(BUDGET);
        var reservation = new Reservation(++turns, (int) next, out, cost);
        input += reservation.input();
        output += out;
        spent = spent.add(cost);
        journal.reserve(reservation);
        check();
        return reservation;
    }

    void reconcile(Reservation r, ChatResponse response, boolean sent, Integer status, long millis) {
        job.check();
        String version = response == null ? null : response.getMetadata().getModel();
        if (version != null && !version.matches("(?:models/)?gemini-[a-zA-Z0-9._-]{1,128}")) version = null;
        Usage usage = null;
        if (response != null && response.getMetadata().getUsage().getNativeUsage()
                instanceof GenerateContentResponseUsageMetadata u) {
            usage = new Usage(u.promptTokenCount().orElse(null), u.candidatesTokenCount().orElse(null),
                    u.totalTokenCount().orElse(null), u.cachedContentTokenCount().orElse(null),
                    u.thoughtsTokenCount().orElse(null), u.toolUsePromptTokenCount().orElse(null));
        }
        boolean known = usage != null && positive(usage.prompt()) && positive(usage.total())
                && usage.candidates() != null && usage.candidates() >= 0
                && count(usage.thoughts()) >= 0 && count(usage.cached()) >= 0 && count(usage.tool()) >= 0;
        String state = response == null ? (sent ? "UNCERTAIN" : "NOT_SENT") : known ? "OBSERVED" : "MISSING";
        BigDecimal charge = r.cost();
        boolean excess = false;
        if (known) {
            long in = (long) usage.prompt() + count(usage.tool());
            long out = (long) usage.candidates() + count(usage.thoughts());
            observedInput += in;
            observedOutput += out;
            long billed = Math.max(usage.total(), in + out);
            excess = in > r.input() || out > r.output() || billed > r.input() + r.output()
                    || usage.candidates() > limits.maxOutputTokens() || count(usage.cached()) > usage.prompt();
            charge = charge.max(pricing.charge(billed));
            spent = spent.add(charge.subtract(r.cost()));
        }
        journal.reconcile(r, new Observation(state, usage, version, status, millis, charge));
        check();
        if (response != null && (!known || excess || version == null || !(version.equals(pricing.model())
                || version.equals("models/" + pricing.model())))) throw stop(BUDGET);
    }

    private static boolean positive(Integer value) { return value != null && value > 0; }
    private static int count(Integer value) { return value == null ? 0 : value; }
}
