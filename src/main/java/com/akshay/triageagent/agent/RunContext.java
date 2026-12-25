package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.akshay.triageagent.config.AgentProperties;
import com.akshay.triageagent.snapshot.RepositorySnapshotManager;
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
    final Set<String> issueUrls = new HashSet<>();
    final Set<Integer> evidence = new HashSet<>();
    final java.util.List<SearchCode.Snippet> snippets = new java.util.ArrayList<>();
    final RepositorySnapshotManager.Handle snapshot;
    final String repository;
    boolean canCollect() { return steps<limits.maxToolCalls() && availableBytes()>=64 && !lastSlot(); }
    private final java.util.function.LongSupplier clock;
    private final long started;
    private int resultAllowance = Integer.MAX_VALUE;
    private int turns, steps, input, output, resultBytes;
    private long observedInput, observedOutput;
    private BigDecimal spent = BigDecimal.ZERO;

    private final java.util.EnumMap<Stage,ValidatedResult.Note> rejections=new java.util.EnumMap<>(Stage.class);
    enum Stage { ANSWER, REPAIR }

    void reject(Stage stage,int turn,ModelOutputException.Reason reason) {
        if (turn<1 || turn>6) throw new IllegalStateException();
        rejections.putIfAbsent(stage,new ValidatedResult.Note(stage.name(),reason.name()+"_T"+turn));
        org.slf4j.LoggerFactory.getLogger(RunContext.class).info(
                "Rejected model content run={} stage={} turn={} reason={}",runId,stage,turn,reason);
    }

    public java.util.List<ValidatedResult.Note> notesFor(ValidatedResult result) {
        var notes=new java.util.ArrayList<ValidatedResult.Note>();
        if (result.fallback()) notes.addAll(result.notes());
        notes.addAll(rejections.values());
        if (!result.fallback()) notes.addAll(result.notes());
        return notes.stream().limit(64).toList();
    }
    long nanoTime() { return clock.getAsLong(); }
    int chargedToolBytes() { return resultBytes; }

    public RunContext(UUID runId, JobContext job, AgentProperties limits, Pricing pricing, RunJournal journal) {
        this(runId,job,limits,pricing,journal,null,null);
    }

    public RunContext(UUID runId,JobContext job,AgentProperties limits,Pricing pricing,RunJournal journal,
                      RepositorySnapshotManager.Handle snapshot,String repository) {
        this(runId,job,limits,pricing,journal,snapshot,repository,System::nanoTime);
    }

    RunContext(UUID runId,JobContext job,AgentProperties limits,Pricing pricing,RunJournal journal,
               RepositorySnapshotManager.Handle snapshot,String repository,java.util.function.LongSupplier clock) {
        this.clock=clock;
        this.started=clock.getAsLong();
        this.snapshot=snapshot;
        this.repository=repository;
        this.runId = runId;
        this.job = job;
        this.limits = limits;
        this.pricing = pricing;
        this.journal = journal;
    }

    public long elapsed() { return TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - started); }

    long remaining() { return limits.runDeadline().toNanos() - (clock.getAsLong() - started); }

    public void check() {
        job.check();
        if (remaining() <= 0) throw stop(DEADLINE);
    }

    RunLimit stop(RunLimit.Reason reason) {
        return new RunLimit(reason);
    }

    int reserveTool() {
        check();
        if (steps >= limits.maxToolCalls() || availableBytes() < 64) throw stop(TOOL_CAP);
        return ++steps;
    }

    int availableBytes() {
        return Math.min(resultAllowance, Math.min(limits.maxResultBytes(), limits.maxToolBytes() - resultBytes));
    }

    void addBytes(String result) {
        int size = Json.bytes(result);
        if (size > availableBytes()) throw stop(TOOL_CAP);
        resultBytes += size;
    }

    boolean lastSlot() { return turns + 1 == limits.maxModelTurns(); }

    // Bound the serialized additions, including JSON escaping. Keep opaque metadata intact.
    static final int ARGUMENT = 4098, TEXT = 512, ID = 1024, METADATA = 2048, ENVELOPE = 768;

    boolean canCollectAndAnswer(long request,long history) {
        resultAllowance = Integer.MAX_VALUE;
        if (!canCollect() || request > limits.maxInputTokens()) return false;
        long first = estimate(request);
        long fixed = history + ARGUMENT + TEXT + ID + METADATA + ENVELOPE;
        int maxOutput = limits.maxOutputTokens()*2;
        int low = 0, high = availableBytes();
        while (low < high) {
            int mid = (low + high + 1)/2;
            long second = estimate(fixed + 2L*mid + 2);
            if (input + first + second <= limits.maxInputTokens()
                    && spent.add(pricing.charge(first+maxOutput)).add(pricing.charge(second+maxOutput))
                    .compareTo(limits.maxCostUsdPerRun()) <= 0) low = mid;
            else high = mid - 1;
        }
        resultAllowance = low;
        return low >= 64;
    }

    private static long estimate(long bytes) { return bytes + (bytes+3)/4 + 512; }

    Reservation reserve(long serializedEstimate) {
        check();
        if (turns >= limits.maxModelTurns()) throw stop(TURN_CAP);
        // One token per serialized UTF-8 byte, plus 25% and fixed envelope allowance.
        if (serializedEstimate < 0 || serializedEstimate > limits.maxInputTokens()) throw stop(BUDGET);
        long next = estimate(serializedEstimate);
        if (next > limits.maxInputTokens() || next + input > limits.maxInputTokens()) throw stop(BUDGET);
        int out = 2 * limits.maxOutputTokens();
        BigDecimal cost = pricing.charge(next + out);
        if (spent.add(cost).compareTo(limits.maxCostUsdPerRun()) > 0) throw stop(BUDGET);
        var reservation = new Reservation(++turns, (int) next, out, cost);
        input += reservation.input();
        output += out;
        spent = spent.add(cost);
        journal.reserve(reservation); // caller owns reconciliation before checking time again
        return reservation;
    }

    void reconcile(Reservation r, ChatResponse response, boolean sent, Integer status, long millis) {
        job.check();
        var metadata = response == null ? null : response.getMetadata();
        String version = metadata == null ? null : metadata.getModel();
        if (version != null && !version.matches("(?:models/)?gemini-[a-zA-Z0-9._-]{1,128}")) version = null;
        Usage usage = null;
        var reported = metadata == null ? null : metadata.getUsage();
        if (reported != null && reported.getNativeUsage()
                instanceof GenerateContentResponseUsageMetadata u) {
            usage = new Usage(u.promptTokenCount().orElse(null), u.candidatesTokenCount().orElse(null),
                    u.totalTokenCount().orElse(null), u.cachedContentTokenCount().orElse(null),
                    u.thoughtsTokenCount().orElse(null), u.toolUsePromptTokenCount().orElse(null));
        }
        // Preserve raw counters, including inconsistent ones. Negative values never offset exposure.
        long in = usage == null ? 0 : Math.max(count(usage.prompt()), count(usage.cached())) + count(usage.tool());
        long out = usage == null ? 0 : count(usage.candidates()) + count(usage.thoughts());
        long total = usage == null ? 0 : count(usage.total());
        boolean known = usage != null && positive(usage.prompt()) && positive(usage.total())
                && usage.candidates() != null && usage.candidates() >= 0
                && optional(usage.thoughts()) && optional(usage.cached()) && optional(usage.tool())
                && count(usage.cached()) <= usage.prompt() && total == in + out;
        String state = response == null ? (sent ? "UNCERTAIN" : "NOT_SENT") : known ? "OBSERVED" : "MISSING";
        long exposure = Math.max(total, in + out);
        BigDecimal charge = r.cost().max(pricing.charge(exposure));
        spent = spent.add(charge.subtract(r.cost()));
        if (known) {
            observedInput += in;
            observedOutput += out;
        }
        boolean excess = in > r.input() || out > r.output() || exposure > r.input() + r.output()
                || (usage != null && count(usage.candidates()) > limits.maxOutputTokens());
        boolean invalid=response != null && (!known || excess || version == null || !(version.equals(pricing.model())
                || version.equals("models/" + pricing.model())));
        try {
            journal.reconcile(r, new Observation(state, usage, version, status, millis, charge, invalid));
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                 | IllegalStateException database) {
            job.check();
            if (!invalid) throw database;
            var integrity=new RunLimit(BUDGET,true);
            integrity.addSuppressed(database);
            throw integrity;
        }
        job.check();
        if (invalid) throw new RunLimit(BUDGET,true);
    }

    private static boolean positive(Integer value) { return value != null && value > 0; }
    private static boolean optional(Integer value) { return value == null || value >= 0; }
    private static long count(Integer value) { return value == null ? 0L : Math.max(0L, value); }
}
