package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import com.akshay.triageagent.queue.RateLimitedException;
import static com.akshay.triageagent.agent.Benchmark.Case;
import static com.akshay.triageagent.agent.Evaluation.Sample;

/** One row per scheduled trial. Only the bounded outcome is exported. */
public final class EvalTrials {
    enum State { UNSTARTED, ATTEMPTED, COMPLETED, FAILED, INTERRUPTED }
    enum Reason { NONE, THROTTLED, BUDGET, DEADLINE, RUN_LIMIT, INTEGRITY, PROVIDER, INTERRUPTED, ASSERTION, EXECUTION }
    public record Outcome(String caseId,int trial,State state,int attempts,int throttles,Reason reason) {}
    @FunctionalInterface public interface Runner { Sample run(Case row) throws Exception; }
    @FunctionalInterface public interface ObservedRunner { Sample run(Case row,EvalDiagnostics trace) throws Exception; }
    @FunctionalInterface interface Pause { void sleep(Duration delay) throws InterruptedException; }

    private static final class Trial {
        final Case row;
        final int number;
        int attempts, throttles;
        State state=State.UNSTARTED;
        Reason reason=Reason.NONE;
        Sample sample;
        final List<EvalDiagnostics> traces=new ArrayList<>();
        EvalDiagnostics.Detail detail() { return EvalDiagnostics.detail(row,number,traces,sample); }
        Trial(Case row,int number) { this.row=row; this.number=number; }
        Outcome outcome() { return new Outcome(row.id(),number,state,attempts,throttles,reason); }
    }

    private final List<Trial> trials=new ArrayList<>();
    private final EvalPlan plan;
    private BigDecimal reserved=BigDecimal.ZERO;
    private boolean started;

    public EvalTrials(EvalPlan plan,List<Case> rows) {
        this.plan=plan;
        var ids=new HashSet<String>();
        for (var row:plan.select(rows)) {
            if (!ids.add(row.id()) || !row.id().matches("fn-[0-9]{3}")) throw new IllegalArgumentException();
            for (int i=1;i<=plan.repetitions();i++) trials.add(new Trial(row,i));
        }
    }

    public void execute(Runner runner) throws Exception { execute(runner,Thread::sleep); }

    void execute(Runner runner,Pause pause) throws Exception {
        executeObserved((row,trace)->runner.run(row),pause);
    }

    public void executeObserved(ObservedRunner runner) throws Exception { executeObserved(runner,Thread::sleep); }

    private void executeObserved(ObservedRunner runner,Pause pause) throws Exception {
        if (started) throw new IllegalStateException();
        started=true;
        for (var t:trials) {
            try {
                for (int retry=0;;retry++) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    try {
                        reserved=plan.reserve(reserved);
                    } catch (IllegalStateException ceiling) {
                        t.reason=Reason.BUDGET;
                        throw ceiling;
                    }
                    t.state=State.ATTEMPTED;
                    t.attempts++;
                    try {
                        var trace=new EvalDiagnostics();
                        t.traces.add(trace);
                        var sample=runner.run(t.row,trace);
                        if (!sample.row().equals(t.row)) throw new IllegalStateException("Wrong evaluation case");
                        t.sample=sample;
                        t.state=State.COMPLETED;
                        break;
                    } catch (RateLimitedException limit) {
                        t.throttles++;
                        var delay=EvalPlan.delay(retry,Instant.now(),limit.retryAt());
                        if (!plan.live() || retry>=2 || delay.compareTo(Duration.ofMinutes(5))>0) throw limit;
                        pause.sleep(delay);
                    }
                }
            } catch (Exception | AssertionError failure) {
                if (failure instanceof InterruptedException || failure instanceof CancellationException
                        || Thread.currentThread().isInterrupted()) {
                    t.state=State.INTERRUPTED;
                    t.reason=Reason.INTERRUPTED;
                } else {
                    if (t.attempts>0) t.state=State.FAILED;
                    if (t.reason==Reason.NONE) t.reason=classify(failure);
                }
                throw failure;
            }
        }
    }

    private static Reason classify(Throwable failure) {
        return switch (failure) {
            case RateLimitedException ignored -> Reason.THROTTLED;
            case ProviderFailure ignored -> Reason.PROVIDER;
            case RunLimit limit -> limit.integrityFailure()?Reason.INTEGRITY:switch(limit.reason()) {
                case "BUDGET" -> Reason.BUDGET;
                case "DEADLINE" -> Reason.DEADLINE;
                default -> Reason.RUN_LIMIT;
            };
            case AssertionError ignored -> Reason.ASSERTION;
            default -> Reason.EXECUTION;
        };
    }

    List<Outcome> outcomes() { return trials.stream().map(Trial::outcome).toList(); }
    List<Sample> samples() { return trials.stream().map(t->t.sample).filter(Objects::nonNull).toList(); }
    public int completed() { return samples().size(); }

    public EvalReport report(String commit,boolean complete) {
        var reason=trials.stream().filter(t->t.reason!=Reason.NONE).map(t->t.reason).findFirst().orElse(Reason.NONE);
        String status=switch (reason) {
            case THROTTLED -> "THROTTLED";
            case BUDGET -> "CEILING";
            case INTERRUPTED -> "INTERRUPTED";
            default -> complete && completed()==trials.size()?"COMPLETE":"ABORTED";
        };
        return EvalReport.build(commit,plan,status,reserved.doubleValue(),outcomes(),samples(),
                trials.stream().map(Trial::detail).toList());
    }
}
