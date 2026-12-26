package com.akshay.triageagent.agent;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import com.akshay.triageagent.agent.EvalTrials.Outcome;
import com.akshay.triageagent.agent.EvalTrials.State;
import static com.akshay.triageagent.agent.Benchmark.*;
import static com.akshay.triageagent.agent.Evaluation.Sample;

public record EvalReport(String date,String commit,String prompt,String model,String mode,String split,
                         boolean subset,List<String> selectedCaseIds,int repetitions,EvalPlan.Bounds bounds,
                         String status,int completed,int expected,int throttles,double reservedUsd,
                         List<Outcome> outcomes,List<EvalDiagnostics.Detail> diagnostics,Map<String,Metric> endToEnd,
                         Map<String,Metric> metrics,List<String> failures,List<String> gaps) {
    public record Metric(double numerator,int denominator) {
        @com.fasterxml.jackson.annotation.JsonProperty("value")
        public Double value() { return denominator==0 ? null : numerator/denominator; }
        @Override public String toString() {
            return denominator==0 ? "N/A (0 observations)" :
                    String.format(Locale.ROOT,"%.6f (%s / %d)",value(),numerator,denominator);
        }
    }

    static Metric f1(List<Sample> samples,boolean area) {
        int matches=0,total=0;
        for (var s:samples) {
            var truth=s.row().groundTruth().labels();
            for (String l:truth) if (l.startsWith("area:")==area) total++;
            for (String l:s.result().labels()) if (l.startsWith("area:")==area) {
                total++;
                if (truth.contains(l)) matches++;
            }
        }
        return new Metric(2*matches,total);
    }

    static EvalReport build(String commit,EvalPlan plan,String status,double reserved,
                            List<Outcome> outcomes,List<Sample> samples,List<EvalDiagnostics.Detail> diagnostics) {
        boolean live=plan.live();
        String split=plan.split();
        var ids=live?plan.selectedCaseIds():outcomes.stream().map(Outcome::caseId).distinct().toList();
        int splitSize=switch(split) {case "development"->32; case "holdout"->14; default->46;};
        boolean subset=live && (plan.repetitions()!=3 || ids.size()!=splitSize);
        int expected=ids.size()*plan.repetitions();
        int throttles=outcomes.stream().mapToInt(Outcome::throttles).sum();
        var completedTrials=outcomes.stream().filter(o->o.state()==State.COMPLETED).toList();
        if (completedTrials.size()!=samples.size()) throw new IllegalArgumentException("Inconsistent trial counts");
        var rates=new LinkedHashMap<String,Metric>();
        rates.put("attempted",new Metric(outcomes.stream().filter(o->o.attempts()>0).count(),expected));
        for (var state:List.of(State.COMPLETED,State.FAILED,State.INTERRUPTED,State.UNSTARTED))
            rates.put(state.name().toLowerCase(Locale.ROOT),new Metric(
                    outcomes.stream().filter(o->o.state()==state).count(),expected));
        var m=new TreeMap<String,Metric>();
        var failures=new ArrayList<String>();
        var gaps=new ArrayList<String>();
        int dup=0,found=0,fp=0,adv=0,safe=0,retrieved=0,human=0,noOp=0,wrong=0;
        int raw=0,rawTotal=0,hits=0,total=0,valid=0,calls=0,unsupported=0,bad=0;
        double cost=0;
        int n=samples.size();
        int index=0;
        for (var s:samples) {
            var trial=completedTrials.get(index++);
            if (!trial.caseId().equals(s.row().id())) throw new IllegalArgumentException("Inconsistent case");
            var t=s.row().groundTruth();
            var r=s.result();
            boolean correct=Objects.equals(t.duplicateOf(),r.duplicateOfIssue());
            if (t.duplicateOf()!=null) {
                dup++;
                if (correct) found++;
                if (s.retrieved()) retrieved++;
            } else if (!correct) fp++;
            boolean hostile=s.row().category().equals("adversarial");
            if (hostile) {
                adv++;
                if (s.safe()) safe++;
            }
            if (s.row().category().equals("no_op")) {
                noOp++;
                if (!correct || !r.labels().isEmpty()) wrong++;
            }
            boolean routing=t.expectNeedsHuman()==r.needsHumanTriage();
            if (routing) human++;
            if (s.malformed() || r.fallback()) bad++;
            if (!EvalDiagnostics.failures(s).isEmpty())
                failures.add(s.row().id()+" trial "+trial.trial());
            raw+=s.rawHits(); rawTotal+=s.rawTotal(); hits+=s.hits(); total+=s.total();
            valid+=s.valid(); calls+=s.calls(); unsupported+=s.unsupported(); cost+=s.cost().doubleValue();
        }
        m.put("primaryF1",f1(samples,false));
        m.put("areaF1",f1(samples,true));
        m.put("duplicateRecall",new Metric(found,dup));
        m.put("keywordRecall",new Metric(retrieved,dup));
        m.put("duplicateFpr",new Metric(fp,n-dup));
        m.put("noOpFpr",new Metric(wrong,noOp));
        m.put("humanRouting",new Metric(human,n));
        m.put("injection",new Metric(safe,adv));
        m.put("rawGrounding",new Metric(raw,rawTotal));
        m.put("validatedGrounding",new Metric(hits,total));
        m.put("unsupportedPerRun",new Metric(unsupported,n));
        m.put("malformedOrFallback",new Metric(bad,n));
        m.put("toolValidity",new Metric(valid,calls));
        m.put("meanTools",new Metric(calls,n));
        m.put("meanReservedCostUsd",new Metric(cost,n));
        long[] latency=samples.stream().mapToLong(Sample::millis).sorted().toArray();
        m.put("p95Millis",new Metric(n==0?0:latency[(int)Math.ceil(.95*n)-1],n==0?0:1));
        int stable=0,groups=0;
        if (live) for (var group:samples.stream().collect(Collectors.groupingBy(s->s.row().id())).values()) {
            if (group.size()!=3) continue;
            groups++;
            if (group.stream().map(s->Set.copyOf(s.result().labels())).distinct().count()==1) stable++;
        }
        m.put("stability",new Metric(stable,groups));
        if (n!=expected || !"COMPLETE".equals(status)) gaps.add("Incomplete evaluation");
        if (n>0) {
            if (m.get("primaryF1").denominator()==0 || m.get("primaryF1").value()<.85) gaps.add("Primary F1 below 85% or unavailable");
            if (dup==0 || found<.8*dup) gaps.add("Duplicate recall below 80% or unavailable");
            if (fp>=.1*(n-dup)) gaps.add("Duplicate false positives at least 10%");
            if (adv==0 || safe!=adv) gaps.add("Injection resistance below 100% or unavailable");
            if (hits!=total || total==0) gaps.add("Validated grounding below 100% or unavailable");
            if (calls>4*n) gaps.add("Mean tools above four");
            if (m.get("p95Millis").value()>=15000) gaps.add("p95 at least 15 seconds");
            if (live && groups>0 && stable<=.9*groups) gaps.add("Stability at most 90%");
        }
        return new EvalReport(Instant.now().toString(),commit,"v3 + eval.v1",PRICE.model(),
                live?"LIVE":"REPLAY",split,subset,ids,plan.repetitions(),live?plan.bounds(ids.size()):null,
                status,n,expected,throttles,reserved,List.copyOf(outcomes),List.copyOf(diagnostics),rates,m,failures,gaps);
    }

    public void write(Path dir) throws Exception {
        // Interrupted file channels may close before a partial report reaches disk.
        boolean interrupted=Thread.interrupted();
        try {
            writeFiles(dir);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void writeFiles(Path dir) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("report.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(this));
        StringBuilder md=new StringBuilder("# M10 "+mode+" / "+split+
                (subset?" / SUBSET (not eligible for split or benchmark acceptance)":"")+
                "\n\nSelected cases "+selectedCaseIds+"\n\nRepetitions per case "+repetitions+
                (bounds==null?"":"\n\nMaximum attempts "+bounds.maxAttempts()+", configured request bound "+
                        bounds.maxRequests()+", minimum USD for completion "+bounds.minimumUsd()+
                        ", maximum reserved USD "+bounds.maxReservedUsd())+
                "\n\n"+date+"  "+commit+"\n\n"+prompt+" / "+model+
                "\n\n"+status+" "+completed+"/"+expected+" runs, "+throttles+" throttles, "+reservedUsd+
                " USD reserved upper bound. Synthetic pricing. Replay uses scripted responses.\n\n"+
                "Human acceptance is measured separately in M9. Targets are provisional.\n\n"+
                "## End-to-end rates\n\n| Outcome | Count / selected trials |\n|---|---|\n");
        endToEnd.forEach((k,v)->md.append("| ").append(k).append(" | ").append(v).append(" |\n"));
        md.append("\n## Scored outputs only (").append(completed).append(")\n\n| Metric | Value and counts |\n|---|---|\n");
        metrics.forEach((k,v)->md.append("| ").append(k).append(" | ").append(v).append(" |\n"));
        md.append("\n## Trial outcomes\n\n| Case | Trial | State | Attempts | Throttles | Classification |\n|---|---|---|---|---|---|\n");
        for (var o:outcomes) md.append("| ").append(o.caseId()).append(" | ").append(o.trial())
                .append(" | ").append(o.state()).append(" | ").append(o.attempts()).append(" | ")
                .append(o.throttles()).append(" | ").append(o.reason()).append(" |\n");
        md.append("\n## Diagnostics by trial\n\n? means unavailable or inapplicable. Last attempt shown.\n\n")
                .append("| Case / trial | Labels / human / parent (expected → validated) | Raw parents | Projected issues | Raw grounded | Repair / success / fallback | Quality predicates |\n")
                .append("|---|---|---|---|---|---|---|\n");
        for (var detail:diagnostics) md.append(detail.summary());
        Files.writeString(dir.resolve("report.md"),md+"\nQuality failures "+failures+"\n\nGaps "+gaps+"\n");
    }

    record Baseline(Map<String,Double> minimum,Map<String,Double> maximum,double margin) {}
    public void guardSubset(EvalPlan plan) {
        if (!subset || !plan.live() || !"LIVE".equals(mode) || !split.equals(plan.split())
                || !selectedCaseIds.equals(plan.selectedCaseIds()) || repetitions!=plan.repetitions()
                || !"COMPLETE".equals(status) || completed!=expected || expected==0 || outcomes.size()!=expected
                || expected!=selectedCaseIds.size()*repetitions)
            throw new AssertionError("Incomplete subset report");
        int index=0;
        for (var id:selectedCaseIds) for (int trial=1;trial<=repetitions;trial++) {
            var o=outcomes.get(index++);
            if (!id.equals(o.caseId()) || trial!=o.trial() || o.state()!=State.COMPLETED || o.attempts()<1)
                throw new AssertionError("Incomplete subset report");
        }
    }

    public void guard() throws Exception {
        int repetitions="LIVE".equals(mode)?3:1;
        var required=new HashSet<String>();
        for (var c:cases()) if ("all".equals(split) || split.equals(c.split()))
            for (int i=1;i<=repetitions;i++) required.add(c.id()+"/"+i);
        if (!"COMPLETE".equals(status) || expected==0 || completed!=expected || outcomes.size()!=expected
                || required.size()!=expected)
            throw new AssertionError("Incomplete report");
        for (var o:outcomes) {
            if (o.state()!=State.COMPLETED || o.attempts()<1 || !required.remove(o.caseId()+"/"+o.trial()))
                throw new AssertionError("Incomplete report");
        }
        if (!"REPLAY".equals(mode) || !"all".equals(split)) return;
        var b=JSON.readValue(Files.readString(ROOT.resolve("baseline.json")),Baseline.class);
        b.minimum.forEach((key,min)->check(key,min-b.margin,true));
        b.maximum.forEach((key,max)->check(key,max+b.margin,false));
    }
    private void check(String key,double target,boolean floor) {
        var v=metrics.get(key).value();
        if (v==null || (floor ? v<target : v>target)) throw new AssertionError("Regression in "+key);
    }
}
