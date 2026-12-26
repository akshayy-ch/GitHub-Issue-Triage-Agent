package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static com.akshay.triageagent.agent.Benchmark.*;

public record EvalPlan(boolean live,String split,BigDecimal ceiling,List<String> selectedCaseIds,int repetitions) {
    public EvalPlan {
        selectedCaseIds=List.copyOf(selectedCaseIds);
        if (repetitions<1 || repetitions>3 || !live && repetitions!=1)
            throw new IllegalArgumentException("Invalid repetitions");
    }

    public static EvalPlan read() throws Exception {
        return read(System.getProperties());
    }

    static EvalPlan read(Properties props) throws Exception {
        String mode=props.getProperty("eval.mode","REPLAY");
        boolean live=mode.equals("LIVE");
        String split=props.getProperty("eval.split",live?"development":"all");
        if (!Set.of("development","holdout","all").contains(split)) throw new IllegalArgumentException("Unknown split");
        String ids=props.getProperty("eval.cases");
        String repeat=props.getProperty("eval.repetitions");
        if (!live) {
            if (!mode.equals("REPLAY") || ids!=null || repeat!=null)
                throw new IllegalArgumentException("Selection options require LIVE");
            return new EvalPlan(false,split,BigDecimal.ZERO,List.of(),1);
        }
        if (!"synthetic-free-tier".equals(props.getProperty("eval.authorize"))
                || Boolean.parseBoolean(props.getProperty("eval.record")))
            throw new IllegalArgumentException("Live evaluation disabled");
        BigDecimal ceiling=new BigDecimal(props.getProperty("eval.ceilingUsd","0"));
        if (ceiling.signum()<=0 || ceiling.compareTo(BigDecimal.valueOf(40))>0)
            throw new IllegalArgumentException("Explicit positive ceiling up to 40 required");
        if (repeat!=null && !repeat.matches("[1-3]")) throw new IllegalArgumentException("Expected 1 to 3 repetitions");
        var requested=new HashSet<String>();
        if (ids!=null) for (var token:ids.split(",",-1)) {
            String id=token.strip();
            if (id.isEmpty() || !requested.add(id)) throw new IllegalArgumentException("Empty or duplicate case ID");
        }
        verifyInputs();
        var selected=cases().stream().filter(c->split.equals("all") || split.equals(c.split()))
                .map(Case::id).filter(id->ids==null || requested.contains(id)).toList();
        if (selected.isEmpty() || ids!=null && selected.size()!=requested.size())
            throw new IllegalArgumentException("Unknown case or case outside split");
        return new EvalPlan(true,split,ceiling,selected,repeat==null?3:Integer.parseInt(repeat));
    }

    public List<Case> select(List<Case> splitRows) {
        if (!live) return splitRows;
        var rows=splitRows.stream().filter(c->selectedCaseIds.contains(c.id())).toList();
        if (!rows.stream().map(Case::id).toList().equals(selectedCaseIds))
            throw new IllegalArgumentException("Selection does not match frozen split");
        return rows;
    }

    public record Bounds(int trials,int maxAttempts,int maxRequests,BigDecimal minimumUsd,BigDecimal maxReservedUsd) {}

    Bounds bounds(int count) {
        int trials=count*repetitions;
        var cost=limits(true).maxCostUsdPerRun();
        int attempts=Math.min(trials*3,ceiling.divideToIntegralValue(cost).intValueExact());
        return new Bounds(trials,attempts,attempts*limits(true).maxModelTurns(),
                cost.multiply(BigDecimal.valueOf(trials)),cost.multiply(BigDecimal.valueOf(attempts)));
    }

    static void verifyInputs() throws Exception {
        var digest=MessageDigest.getInstance("SHA-256");
        for (String path:List.of("fixtures/v1/catalog.json","fixtures/v1/early/src/Exporter.java",
                "fixtures/v1/early/src/WatchFilter.java","fixtures/v1/late/src/Exporter.java",
                "fixtures/v1/late/src/WatchFilter.java","triage_benchmark.json")) {
            var bytes=Files.readString(ROOT.resolve(path)).replace("\r\n","\n");
            if (!path.equals("triage_benchmark.json")) {
                try (var resource=Objects.requireNonNull(EvalPlan.class.getResourceAsStream("/evals/"+path))) {
                    if (!bytes.equals(new String(resource.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)
                            .replace("\r\n","\n"))) throw new IllegalArgumentException("Stale fixture");
                }
            }
            digest.update(bytes.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals("2ffd9526e83a68b7df1d71d700b5eab776fc94b8bf53237314290bd83496f61b"))
            throw new IllegalArgumentException("Unapproved synthetic inputs");
    }
    public GeminiTransport transport() {
        if (!live) return null;
        String key=System.getenv("EVAL_FREE_TIER_KEY");
        if (key==null || key.isBlank()) throw new IllegalArgumentException("Dedicated free-tier key required");
        return new GeminiTransport(key);
    }
    public BigDecimal reserve(BigDecimal spent) {
        if (!live) return spent;
        var next=spent.add(limits(true).maxCostUsdPerRun());
        if (next.compareTo(ceiling)>0) throw new IllegalStateException("Evaluation ceiling reached");
        return next;
    }
    public static Duration delay(int retry,Instant now,Instant retryAt) {
        var wait=Duration.between(now,retryAt);
        var backoff=Duration.ofSeconds(5L<<retry);
        return wait.compareTo(backoff)>0 ? wait : backoff;
    }
}
