package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.akshay.triageagent.queue.RateLimitedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.akshay.triageagent.agent.Benchmark.*;
import static com.akshay.triageagent.agent.EvalTrials.State.*;
import static com.akshay.triageagent.agent.EvalTrials.Reason;
import static org.assertj.core.api.Assertions.*;

class EvalTrialsTests {
    private static Evaluation.Sample success(Case row) {
        var r=new ValidatedResult(List.of("bug"),null,"Summary","Reason","Review.",
                TriageResult.Confidence.MEDIUM,false,List.of(),List.of(),false);
        return new Evaluation.Sample(row,r,1,BigDecimal.ZERO,0,0,0,0,0,0,0,true,false,false);
    }

    private static EvalTrials trials(String ceiling) throws Exception {
        return new EvalTrials(new EvalPlan(true,"all",new BigDecimal(ceiling),List.of("fn-001"),3),
                List.of(cases().getFirst()));
    }

    @Test void failedTrialAndUnstartedTailSurviveBothReports(@TempDir Path dir) throws Exception {
        var t=trials("1");
        var calls=new AtomicInteger();
        assertThatThrownBy(()->t.execute(row->{
            if (calls.incrementAndGet()==2) throw new IllegalStateException("private-provider-detail");
            return success(row);
        })).isInstanceOf(IllegalStateException.class);
        var r=t.report("sha",false);
        assertThat(r.outcomes()).extracting(EvalTrials.Outcome::state).containsExactly(COMPLETED,FAILED,UNSTARTED);
        assertThat(r.endToEnd().get("attempted").value()).isEqualTo(2.0/3);
        assertThat(r.endToEnd().get("completed").value()).isEqualTo(1.0/3);
        assertThat(r.endToEnd().get("failed").value()).isEqualTo(1.0/3);
        assertThat(r.metrics().get("humanRouting")).isEqualTo(new EvalReport.Metric(1,1));
        assertThat(r.failures()).isEmpty();
        assertThatThrownBy(r::guard).hasMessage("Incomplete report");
        r.write(dir);
        String json=Files.readString(dir.resolve("report.json"));
        String md=Files.readString(dir.resolve("report.md"));
        assertThat(json+md).doesNotContain("private-provider-detail","IllegalStateException","Summary");
        assertThat(JSON.readTree(json).at("/outcomes/1/trial").asInt()).isEqualTo(2);
        assertThat(JSON.readTree(json).at("/outcomes/1/reason").asString()).isEqualTo("EXECUTION");
        assertThat(md).contains("fn-001 | 2 | FAILED | 1 | 0 | EXECUTION","fn-001 | 3 | UNSTARTED");
    }

    @Test void interruptedBackoffRetainsTrialWithoutQualityPenalty() throws Exception {
        var t=trials("1");
        assertThatThrownBy(()->t.execute(row->{throw new RateLimitedException(Instant.EPOCH);},
                delay->{throw new InterruptedException();})).isInstanceOf(InterruptedException.class);
        var r=t.report("sha",false);
        assertThat(r.status()).isEqualTo("INTERRUPTED");
        assertThat(r.outcomes().getFirst()).isEqualTo(new EvalTrials.Outcome("fn-001",1,INTERRUPTED,1,1,Reason.INTERRUPTED));
        assertThat(r.metrics().get("humanRouting").value()).isNull();
        assertThat(r.endToEnd().get("interrupted").value()).isEqualTo(1.0/3);
        assertThatThrownBy(r::guard).hasMessage("Incomplete report");
    }

    @Test void interruptedThreadWritesPartialReportsAndRetainsInterrupt(@TempDir Path dir) throws Exception {
        var t=trials("1");
        try {
            assertThatThrownBy(()->t.execute(row->{
                Thread.currentThread().interrupt();
                throw new IllegalStateException();
            })).isInstanceOf(IllegalStateException.class);
            t.report("sha",false).write(dir);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(Files.readString(dir.resolve("report.md"))).contains("fn-001 | 1 | INTERRUPTED");
        assertThat(JSON.readTree(Files.readString(dir.resolve("report.json")))
                .at("/outcomes/0/state").asString()).isEqualTo("INTERRUPTED");
    }

    @Test void retriesDoNotInflateTrialCountsAndSubsetCannotPassFullGuard() throws Exception {
        var t=trials("1");
        var calls=new AtomicInteger();
        t.execute(row->{
            if (calls.incrementAndGet()==1) throw new RateLimitedException(Instant.EPOCH);
            return success(row);
        },delay->{});
        var r=t.report("sha",true);
        assertThat(r.outcomes().getFirst()).isEqualTo(new EvalTrials.Outcome("fn-001",1,COMPLETED,2,1,Reason.NONE));
        assertThat(r.completed()).isEqualTo(3);
        assertThat(r.throttles()).isOne();
        assertThat(r.endToEnd().get("completed").value()).isOne();
        assertThat(r.metrics().get("stability").value()).isOne();
        assertThatThrownBy(r::guard).hasMessage("Incomplete report");
    }

    @Test void throttleExhaustionIsOperational() throws Exception {
        var t=trials("1");
        assertThatThrownBy(()->t.execute(row->{throw new RateLimitedException(Instant.EPOCH);},delay->{}))
                .isInstanceOf(RateLimitedException.class);
        var r=t.report("sha",false);
        assertThat(r.outcomes().getFirst()).isEqualTo(new EvalTrials.Outcome("fn-001",1,FAILED,3,3,Reason.THROTTLED));
        assertThat(r.status()).isEqualTo("THROTTLED");
        assertThat(r.failures()).isEmpty();
    }

    @Test void budgetBeforeAndAfterDispatch() throws Exception {
        var t=trials("0.25");
        assertThatThrownBy(()->t.execute(EvalTrialsTests::success)).isInstanceOf(IllegalStateException.class);
        var r=t.report("sha",false);
        assertThat(r.outcomes().get(1)).isEqualTo(new EvalTrials.Outcome("fn-001",2,UNSTARTED,0,0,Reason.BUDGET));
        assertThat(r.endToEnd().get("attempted").numerator()).isOne();
        var active=trials("1");
        assertThatThrownBy(()->active.execute(row->{throw new RunLimit(RunLimit.Reason.BUDGET);}))
                .isInstanceOf(RunLimit.class);
        assertThat(active.outcomes().getFirst()).isEqualTo(new EvalTrials.Outcome("fn-001",1,FAILED,1,0,Reason.BUDGET));
        assertThat(active.completed()).isZero();
    }
}
