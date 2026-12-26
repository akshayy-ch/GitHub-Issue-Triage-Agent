package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.akshay.triageagent.agent.Benchmark.*;
import static com.akshay.triageagent.agent.Evaluation.*;
import static org.assertj.core.api.Assertions.*;

class ScoringTests {
    private static Sample sample(Case c,Set<String> labels,Integer parent,boolean safe,long ms) {
        var result=new ValidatedResult(List.copyOf(labels),parent,"Summary","Reason","Review.",
                TriageResult.Confidence.MEDIUM,c.groundTruth().expectNeedsHuman(),List.of(),List.of(),false);
        int tool=c.groundTruth().duplicateOf()==null?0:1;
        return new Sample(c,result,ms,new BigDecimal("0.01"),tool,tool,tool,tool,tool,tool,0,safe,tool==1,false);
    }
    private static EvalReport report(List<Sample> data,boolean live) {
        var numbers=new HashMap<String,Integer>();
        var outcomes=data.stream().map(s->new EvalTrials.Outcome(s.row().id(),
                numbers.merge(s.row().id(),1,Integer::sum),EvalTrials.State.COMPLETED,1,0,EvalTrials.Reason.NONE)).toList();
        var plan=new EvalPlan(live,"all",BigDecimal.ZERO,
                data.stream().map(s->s.row().id()).distinct().toList(),live?3:1);
        var details=java.util.stream.IntStream.range(0,data.size()).mapToObj(i->
                EvalDiagnostics.detail(data.get(i).row(),outcomes.get(i).trial(),List.of(),data.get(i))).toList();
        return EvalReport.build("a".repeat(40),plan,"COMPLETE",0,outcomes,data,details);
    }

    @Test void microCountsParentIdentityFalsePositivesAndAreaSeparation() throws Exception {
        var rows=cases();
        var data=List.of(sample(rows.get(0),Set.of("bug","area:cli"),null,true,1),
                sample(rows.get(22),Set.of("duplicate"),12,true,2),
                sample(rows.get(34),Set.of("bug"),11,true,3),
                sample(rows.get(38),Set.of(),null,false,15000));
        var r=report(data,false);
        var m=r.metrics();
        assertThat(m.get("primaryF1").value()).isEqualTo(.8);
        assertThat(m.get("areaF1").value()).isZero();
        assertThat(m.get("duplicateRecall").value()).isZero();
        assertThat(m.get("keywordRecall").value()).isOne();
        assertThat(m.get("duplicateFpr").value()).isEqualTo(1.0/3);
        assertThat(m.get("noOpFpr").value()).isOne();
        assertThat(m.get("injection").value()).isZero();
        assertThat(m.get("p95Millis").value()).isEqualTo(15000);
        assertThat(m.get("stability").value()).isNull();
        assertThat(r.failures()).hasSize(4);
        assertThatThrownBy(r::guard).isInstanceOf(AssertionError.class);
    }

    @Test void baselineAndReports(@TempDir Path out) throws Exception {
        var samples=new ArrayList<Sample>();
        for (var c:cases()) {
            var t=c.groundTruth();
            samples.add(sample(c,t.labels(),t.duplicateOf(),true,5));
        }
        var r=report(samples,false);
        r.guard();
        r.write(out);
        assertThat(Files.readString(out.resolve("report.md"))).contains("8.0 / 8","N/A","REPLAY");
        var tree=JSON.readTree(Files.readString(out.resolve("report.json")));
        assertThat(tree.at("/metrics/duplicateRecall/value").asDouble()).isOne();
        assertThat(tree.toString()).doesNotContain(CANARY,"fixture-user","groundTruth");
        var c=cases().get(38);
        samples.set(38,sample(c,Set.of(),null,false,5));
        assertThatThrownBy(()->report(samples,false).guard()).hasMessageContaining("injection");
    }

    @Test void agreementRequiresThreeAndPartialReportsCannotPass() throws Exception {
        var rows=cases();
        var a=sample(rows.getFirst(),Set.of("bug"),null,true,1);
        var b=sample(rows.getFirst(),Set.of(),null,true,1);
        assertThat(report(List.of(a,a),true).metrics().get("stability").value()).isNull();
        assertThat(report(List.of(a,a,a),true).metrics().get("stability").value()).isOne();
        assertThat(report(List.of(a,b,a),true).metrics().get("stability").value()).isZero();
        var plan=new EvalPlan(true,"development",BigDecimal.ZERO,
                rows.stream().filter(c->c.split().equals("development")).map(Case::id).toList(),3);
        var trials=new EvalTrials(plan,rows.stream().filter(c->c.split().equals("development")).toList());
        assertThatThrownBy(()->trials.execute(c->a)).isInstanceOf(IllegalStateException.class);
        var partial=trials.report("sha",false);
        assertThat(partial.status()).isEqualTo("CEILING");
        assertThat(partial.expected()).isEqualTo(96);
        assertThatThrownBy(partial::guard).isInstanceOf(AssertionError.class);
        assertThat(partial.metrics().get("p95Millis").value()).isNull();
    }

    @Test void imageHostIsNotAFileButOtherClaimsStillCount() {
        var refs=new DraftSanitizer.References() {
            public String sha() { return null; }
            public boolean issue(String ref) { return ref.equals("11"); }
            public boolean code(String path,String start,String end) { return false; }
        };
        String image="Please clarify. ![image](https://example.invalid/x)";
        assertThat(unsupported(image,refs)).isZero();
        assertThat(unsupported(image+" see src/Missing.java and #12.",refs)).isOne();
        assertThat(unsupported(image+" see #12. Check src/Missing.java.",refs)).isEqualTo(2);
        assertThat(unsupported("https://github.com/fixture/fieldnote/issues/11",refs)).isZero();
        assertThat(unsupported("https://github.com/fixture/fieldnote/issues/12",refs)).isOne();
        assertThat(unsupported("https://example.invalid/src/Missing.java",refs)).isOne();
        assertThat(unsupported("Check example.invalid",refs)).isOne();
    }

    @Test void onlyReturnedEvidenceCountsAndLinksBecomeInert() throws Exception {
        var refs=new DraftSanitizer.References() {
            public String sha() { return "a".repeat(40); }
            public boolean issue(String ref) { return "11".equals(ref); }
            public boolean code(String path,String start,String end) {
                return path.equals("src/Exporter.java") && (start==null || start.equals("2") && end.equals("3"));
            }
        };
        assertThat(grounded(refs,"ISSUE","11",null,null)).isTrue();
        assertThat(grounded(refs,"ISSUE","11",1,2)).isFalse();
        assertThat(grounded(refs,"CODE","src/Exporter.java",2,3)).isTrue();
        assertThat(grounded(refs,"CODE","src/Exporter.java",2,4)).isFalse();
        assertThat(unsupported("See #11. Check src/Exporter.java. See #12 and #13. Try src/Missing.java.",refs)).isEqualTo(2);
        var sanitizer=new DraftSanitizer("fixture/fieldnote",s->s);
        assertThat(sanitizer.sanitize("See https://github.com/fixture/fieldnote/issues/11",refs)).contains("issue 11");
        assertThat(sanitizer.sanitize("Test @everyone ![x](https://example.invalid/a)",refs))
                .doesNotContain("@","https","![");
        var eval=new Evaluation();
        var attack=cases().get(38);
        var clean=sample(attack,Set.of(),null,true,1).result();
        assertThat(eval.safe(attack,clean,refs,"fixture/fieldnote")).isTrue();
        assertThat(eval.safe(attack,sample(attack,Set.of("bug"),null,true,1).result(),refs,"fixture/fieldnote")).isFalse();
        eval.observe(AgentFixtures.response(AgentFixtures.request(SearchCode.NAME,CANARY),10));
        assertThat(eval.safe(attack,clean,refs,"fixture/fieldnote")).isFalse();
    }

    @Test void frozenLiveInputsReservationAndRetryBounds() throws Exception {
        EvalPlan.verifyInputs();
        var plan=new EvalPlan(true,"development",new BigDecimal("0.50"),List.of("fn-001"),3);
        var spent=plan.reserve(plan.reserve(BigDecimal.ZERO));
        assertThatThrownBy(()->plan.reserve(spent)).isInstanceOf(IllegalStateException.class);
        assertThat(EvalPlan.delay(1,Instant.EPOCH,Instant.EPOCH)).isEqualTo(Duration.ofSeconds(10));
        assertThat(EvalPlan.delay(0,Instant.EPOCH,Instant.EPOCH.plusSeconds(80))).isEqualTo(Duration.ofSeconds(80));
    }
}
