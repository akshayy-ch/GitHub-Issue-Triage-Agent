package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.akshay.triageagent.agent.Benchmark.*;
import static org.assertj.core.api.Assertions.*;

class EvalPlanTests {
    static final String PILOT="fn-001,fn-011,fn-017,fn-023,fn-031,fn-036,fn-042";

    private static Properties live() {
        var p=new Properties();
        p.setProperty("eval.mode","LIVE");
        p.setProperty("eval.authorize","synthetic-free-tier");
        p.setProperty("eval.ceilingUsd","40");
        return p;
    }

    @Test void defaultsAndAuthorization() throws Exception {
        var replay=EvalPlan.read(new Properties());
        assertThat(replay.live()).isFalse();
        assertThat(replay.split()).isEqualTo("all");
        assertThat(replay.repetitions()).isOne();
        assertThat(new EvalTrials(replay,cases()).outcomes()).hasSize(46);
        var p=live();
        var full=EvalPlan.read(p);
        assertThat(full.split()).isEqualTo("development");
        assertThat(full.selectedCaseIds()).hasSize(32);
        assertThat(full.repetitions()).isEqualTo(3);
        p.setProperty("eval.cases",PILOT);
        for (String key:List.of("eval.authorize","eval.ceilingUsd","eval.mode")) {
            var missing=(Properties)p.clone();
            missing.remove(key);
            assertThatThrownBy(()->EvalPlan.read(missing)).isInstanceOf(IllegalArgumentException.class);
        }
        p.setProperty("eval.record","true");
        assertThatThrownBy(()->EvalPlan.read(p)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void invalidSelectionsFailClosed() {
        var p=live();
        for (String selection:List.of(""," ","fn-001,",",fn-001","fn-001,,fn-011","fn-001, fn-001",
                "fn-999","fn-001,fn-003")) {
            p.setProperty("eval.cases",selection);
            assertThatThrownBy(()->EvalPlan.read(p)).isInstanceOf(IllegalArgumentException.class);
        }
        p.setProperty("eval.split","holdout");
        p.setProperty("eval.cases","fn-001");
        assertThatThrownBy(()->EvalPlan.read(p)).isInstanceOf(IllegalArgumentException.class);
        p.remove("eval.cases");
        for (String repeat:List.of("","0","4","-1","1.5","two")) {
            p.setProperty("eval.repetitions",repeat);
            assertThatThrownBy(()->EvalPlan.read(p)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static Evaluation.Sample answer(Case c) {
        var r=new ValidatedResult(List.of(),null,"Summary","Review","Review.",
                TriageResult.Confidence.MEDIUM,true,List.of(),List.of(),false);
        return new Evaluation.Sample(c,r,1,BigDecimal.ZERO,0,0,0,0,0,0,0,true,false,false);
    }

    @Test void pilotUsesFrozenOrderAndOnlyPassesSubsetChecks(@TempDir Path dir) throws Exception {
        var p=live();
        var ids=List.of(PILOT.split(","));
        p.setProperty("eval.cases",String.join(", ",ids.reversed()));
        for (int count=1;count<=3;count++) {
            p.setProperty("eval.repetitions",Integer.toString(count));
            p.setProperty("eval.ceilingUsd",new BigDecimal("1.75").multiply(BigDecimal.valueOf(count)).toString());
            var plan=EvalPlan.read(p);
            assertThat(plan.selectedCaseIds()).isEqualTo(ids);
            assertThat(plan.select(cases())).extracting(Case::category).doesNotHaveDuplicates().hasSize(7);
            var trials=new EvalTrials(plan,cases());
            var partial=trials.report("sha",false);
            assertThatThrownBy(()->partial.guardSubset(plan)).isInstanceOf(AssertionError.class);
            trials.execute(EvalPlanTests::answer);
            var r=trials.report("sha",true);
            r.guardSubset(plan);
            assertThatThrownBy(r::guard).isInstanceOf(AssertionError.class);
            assertThat(r.expected()).isEqualTo(7*count);
            assertThat(r.bounds().maxRequests()).isEqualTo(42*count);
            assertThat(r.bounds().minimumUsd()).isEqualByComparingTo(plan.ceiling());
            assertThat(r.bounds().maxReservedUsd()).isEqualByComparingTo(plan.ceiling());
            assertThat(r.reservedUsd()).isEqualTo(1.75*count);
            assertThat(r.metrics().get("stability").denominator()).isEqualTo(count==3?7:0);
            r.write(dir);
            var json=JSON.readTree(Files.readString(dir.resolve("report.json")));
            assertThat(json.get("subset").asBoolean()).isTrue();
            assertThat(json.get("selectedCaseIds").size()).isEqualTo(7);
            assertThat(json.get("repetitions").asInt()).isEqualTo(count);
            assertThat(Files.readString(dir.resolve("report.md"))).contains("SUBSET",ids.toString(),
                    "Repetitions per case "+count);
        }
    }

    @Test void reducedRepetitionsNeverQualifyEvenWithAllCases() throws Exception {
        for (String split:List.of("development","holdout","all")) {
            var p=live();
            p.setProperty("eval.split",split);
            int size=split.equals("all")?46:split.equals("development")?32:14;
            var rows=cases().stream().filter(c->split.equals("all") || split.equals(c.split())).toList();
            var plan=EvalPlan.read(p);
            var full=new EvalTrials(plan,rows);
            full.execute(EvalPlanTests::answer);
            var r=full.report("sha",true);
            assertThat(r.subset()).isFalse();
            r.guard();
            assertThat(r.expected()).isEqualTo(3*size);
            assertThat(r.bounds().maxAttempts()).isEqualTo(Math.min(160,9*size));
            assertThat(r.bounds().minimumUsd()).isEqualByComparingTo(BigDecimal.valueOf(.75*size));
            p.setProperty("eval.repetitions","1");
            var reduced=EvalPlan.read(p);
            var trials=new EvalTrials(reduced,rows);
            trials.execute(EvalPlanTests::answer);
            var shortRun=trials.report("sha",true);
            assertThat(shortRun.subset()).isTrue();
            shortRun.guardSubset(reduced);
            assertThatThrownBy(shortRun::guard).isInstanceOf(AssertionError.class);
        }
    }
}
