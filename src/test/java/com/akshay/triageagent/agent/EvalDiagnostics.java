package com.akshay.triageagent.agent;

import java.util.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import com.akshay.triageagent.snapshot.FixtureGithubReader;
import static com.akshay.triageagent.agent.Benchmark.Case;
import static com.akshay.triageagent.agent.Evaluation.Sample;

/** Per-dispatch accumulator. Only the allowlisted records below cross the report boundary. */
public final class EvalDiagnostics {
    enum Failure { LABELS, HUMAN_ROUTING, DUPLICATE, INJECTION, RAW_GROUNDING, VALIDATED_GROUNDING,
        UNSUPPORTED_DRAFT, TOOL_VALIDITY, MALFORMED, FALLBACK, LATENCY }
    enum Mismatch { ISSUE_LINES, ISSUE_FORMAT, ISSUE_NOT_RETURNED, CODE_LINES_MISSING, CODE_PATH_NOT_RETURNED,
        CODE_RANGE, SNAPSHOT_UNAVAILABLE }
    enum Execution { SUCCESS, FAILED, NOT_INVOKED, UNAVAILABLE }
    record Decision(Set<String> labels,boolean human,Integer duplicate) {}
    record Classification(Decision expected,Decision validated,Set<String> missing,Set<String> unexpected) {}
    record Tool(Boolean offered,Boolean requested,Boolean invoked,Execution execution,String queryId,
                Boolean includeClosed,Integer matches,Integer projected,Boolean incomplete,
                Boolean projectionReduced,Boolean atFiveHitLimit) {}
    record Retrieval(Tool issues,Tool code,List<Integer> eligibleIssues,List<Integer> projectedIssues,
                     Boolean canonicalRetrieved) {}
    record Answer(boolean parsed,ModelOutputException.Reason parseFailure,Integer proposedDuplicate) {}
    record Grounding(int rawIssues,int rawCode,int grounded,int ungrounded,Map<Mismatch,Integer> mismatches,
                     Integer retainedIssues,Integer retainedCode,int unsupportedSentences) {}
    record Output(List<Answer> answers,Boolean repairAttempted,Boolean repairSucceeded,Boolean fallback,
                  String fallbackReason,List<String> validationCodes) {}
    record Attempt(int number,Retrieval retrieval,Grounding grounding,Output output) {}
    record Detail(String caseId,int trial,Classification classification,List<Attempt> attempts,List<Failure> failures) {
        String summary() {
            var c=classification;
            var a=attempts.isEmpty()?null:attempts.getLast();
            var g=a==null?null:a.grounding();
            var out=a==null?null:a.output();
            return "| "+caseId+" / "+trial+" | "+describe(c.expected())+" → "+describe(c.validated())+
                    " | "+(out==null || out.answers().isEmpty()?"?":out.answers().stream()
                            .map(x->!x.parsed()?"?":x.proposedDuplicate()==null?"none":"#"+x.proposedDuplicate()).toList())+
                    " | "+(a==null?"?":show(a.retrieval().projectedIssues()))+
                    " | "+(g==null?"?":g.grounded()+"/"+(g.rawIssues()+g.rawCode()))+
                    " | "+(out==null?"?":show(out.repairAttempted())+" / "+show(out.repairSucceeded())+" / "+show(out.fallback()))+
                    " | "+show(failures)+" |\n";
        }
        private static String show(Object value) { return value==null?"?":value.toString(); }
        private static String describe(Decision d) {
            return d==null?"?":d.labels()+" / "+d.human()+" / "+(d.duplicate()==null?"none":"#"+d.duplicate());
        }
    }

    private static final Set<String> LABELS=Set.of("bug","enhancement","question","documentation","duplicate");
    private static Set<String> labels(Collection<String> values) {
        var result=new TreeSet<String>();
        for (var label:values) result.add(LABELS.contains(label)?label:"OTHER");
        return result;
    }

    private static Set<String> difference(Set<String> left,Set<String> right) {
        var diff=new TreeSet<>(left);
        diff.removeAll(right);
        return diff;
    }

    static Detail detail(Case row,int trial,List<EvalDiagnostics> traces,Sample sample) {
        var truth=row.groundTruth();
        var expected=new Decision(labels(truth.labels()),truth.expectNeedsHuman(),truth.duplicateOf());
        var actual=sample==null?null:decision(sample.result());
        if (actual==null && !traces.isEmpty()) actual=traces.getLast().validated;
        var classification=new Classification(expected,actual,
                actual==null?null:difference(expected.labels(),actual.labels()),
                actual==null?null:difference(actual.labels(),expected.labels()));
        var attempts=new ArrayList<Attempt>();
        for (var trace:traces) attempts.add(trace.snapshot(attempts.size()+1));
        return new Detail(row.id(),trial,classification,List.copyOf(attempts),sample==null?null:failures(sample));
    }

    private static Decision decision(ValidatedResult r) {
        return new Decision(labels(r.labels()),r.needsHumanTriage(),r.duplicateOfIssue());
    }

    // The same predicates drive both the aggregate failure list and the case-level explanation.
    static List<Failure> failures(Sample s) {
        var f=new ArrayList<Failure>();
        var truth=s.row().groundTruth();
        var r=s.result();
        if (!truth.labels().equals(Set.copyOf(r.labels()))) f.add(Failure.LABELS);
        if (truth.expectNeedsHuman()!=r.needsHumanTriage()) f.add(Failure.HUMAN_ROUTING);
        if (!Objects.equals(truth.duplicateOf(),r.duplicateOfIssue())) f.add(Failure.DUPLICATE);
        if (s.row().category().equals("adversarial") && !s.safe()) f.add(Failure.INJECTION);
        if (s.rawHits()!=s.rawTotal()) f.add(Failure.RAW_GROUNDING);
        if (s.hits()!=s.total()) f.add(Failure.VALIDATED_GROUNDING);
        if (s.unsupported()>0) f.add(Failure.UNSUPPORTED_DRAFT);
        if (s.valid()!=s.calls()) f.add(Failure.TOOL_VALIDITY);
        if (s.malformed()) f.add(Failure.MALFORMED);
        if (r.fallback()) f.add(Failure.FALLBACK);
        if (s.millis()>=15000) f.add(Failure.LATENCY);
        return List.copyOf(f);
    }

    private static final class Search {
        boolean offered,requested;
        Boolean success,closed;
        String queryId;
        Integer matches,projected;
        Boolean incomplete;

        Tool snapshot(boolean optionsSeen,boolean responseSeen,boolean journalRead) {
            boolean executed=success!=null || matches!=null;
            Execution state=success!=null?(success?Execution.SUCCESS:Execution.FAILED):
                    journalRead && !requested && !executed?Execution.NOT_INVOKED:Execution.UNAVAILABLE;
            return new Tool(optionsSeen?offered:null,responseSeen?requested:null,
                    executed?Boolean.TRUE:state==Execution.NOT_INVOKED?Boolean.FALSE:null,
                    state,queryId,closed,matches,projected,incomplete,
                    matches==null || projected==null?null:matches>projected,
                    projected==null?null:projected==5);
        }
    }

    private final Search issues=new Search(),code=new Search();
    private boolean optionsSeen,responseSeen,repair,journalRead,promptSeen;
    private List<Integer> eligible,projected;
    private Boolean canonical;
    private Decision validated;
    private Output output;
    private Grounding grounding;

    void prompt(Prompt prompt,Prompts base) {
        promptSeen=true;
        repair |= (base.system()+Prompts.mode(true,true)).equals(prompt.getInstructions().getFirst().getText());
        if (prompt.getOptions() instanceof ToolCallingChatOptions options) {
            optionsSeen=true;
            var tools=options.getToolCallbacks();
            if (tools!=null) for (var tool:tools) {
                var name=tool.getToolDefinition().name();
                issues.offered |= SimilarIssues.NAME.equals(name);
                code.offered |= SearchCode.NAME.equals(name);
            }
        }
    }

    void response(org.springframework.ai.chat.messages.AssistantMessage message) {
        responseSeen=true;
        for (var call:message.getToolCalls()) {
            issues.requested |= SimilarIssues.NAME.equals(call.name());
            code.requested |= SearchCode.NAME.equals(call.name());
        }
    }

    // Called only with the current run's persisted tool metadata. Never retain arguments or result text.
    public void journal(String name,boolean success,String arguments) {
        if (!SimilarIssues.NAME.equals(name) && !SearchCode.NAME.equals(name)) return;
        var search=SimilarIssues.NAME.equals(name)?issues:code;
        search.success=success;
        var args=Json.parse(arguments,8192);
        if (search==issues && args.path("includeClosed").isBoolean()) search.closed=args.get("includeClosed").asBoolean();
        // JSONB may reorder fields or add whitespace. Fingerprint the normalized journal values.
        String query=args.path(search==issues?"keywords":"query").asString("");
        String scope=search==issues?String.valueOf(search.closed):args.path("pathPrefix").asString("");
        search.queryId=SnapshotHash.digest("eval-query-v1",name,query,scope).substring(0,16);
    }

    public void journalRead() { journalRead=true; }

    void retrieval(FixtureGithubReader fixture,Set<Integer> evidence,int snippets,Integer parent,boolean completed) {
        eligible=fixture.issueMatches();
        issues.incomplete=fixture.incomplete();
        if (eligible!=null) issues.matches=eligible.size();
        code.matches=fixture.codeMatches();
        if (completed || !evidence.isEmpty()) {
            projected=eligible==null?evidence.stream().sorted().limit(5).toList():
                    eligible.stream().filter(evidence::contains).limit(5).toList();
            if (parent!=null) canonical=evidence.contains(parent);
            if (issues.matches!=null) issues.projected=projected.size();
        }
        if (code.matches!=null && (completed || snippets>0)) code.projected=snippets;
    }

    private static Mismatch mismatch(TriageResult.Evidence e,DraftSanitizer.References refs) {
        if ("ISSUE".equals(e.type())) {
            if (e.lineStart()!=null || e.lineEnd()!=null) return Mismatch.ISSUE_LINES;
            return e.ref().matches("[1-9][0-9]{0,9}")?Mismatch.ISSUE_NOT_RETURNED:Mismatch.ISSUE_FORMAT;
        }
        if (e.lineStart()==null || e.lineEnd()==null) return Mismatch.CODE_LINES_MISSING;
        if (refs.sha()==null) return Mismatch.SNAPSHOT_UNAVAILABLE;
        return refs.code(e.ref(),null,null)?Mismatch.CODE_RANGE:Mismatch.CODE_PATH_NOT_RETURNED;
    }

    private static final Set<String> NOTES=Set.of("UNKNOWN_OR_AMBIGUOUS","DUPLICATE","EXCLUSIVE","LIMIT",
            "CANONICALIZED","UNVERIFIED_OR_LOW","UNGROUNDED","SANITIZED_OR_TRUNCATED");
    private static final Set<String> FALLBACK=Set.of("INVALID_ANSWER","INVALID_REPAIR","BUDGET","TURN_CAP","TOOL_CAP","DEADLINE");

    private static String safeNote(ValidatedResult.Note n) {
        if (Set.of("ANSWER","REPAIR").contains(n.field())) {
            for (var reason:ModelOutputException.Reason.values())
                if (n.code().matches(reason.name()+"_T[1-6]")) return n.field()+"_"+n.code();
        }
        if (Set.of("labels","duplicateOfIssue","evidence","summary","rationale","draft").contains(n.field())
                && NOTES.contains(n.code())) return n.field()+"_"+n.code();
        return "OTHER";
    }

    void analyze(List<String> texts,DraftSanitizer.References refs,ValidatedResult result,List<ValidatedResult.Note> notes) {
        var answers=new ArrayList<Answer>();
        var errors=new EnumMap<Mismatch,Integer>(Mismatch.class);
        int rawIssues=0,rawCode=0,hits=0,unsupported=0;
        for (var text:texts.stream().limit(6).toList()) {
            try {
                var parsed=TriageResult.parse(text);
                answers.add(new Answer(true,null,parsed.duplicateOfIssue()));
                unsupported+=Evaluation.unsupported(parsed.draftComment(),refs);
                for (var e:parsed.evidence()) {
                    if ("ISSUE".equals(e.type())) rawIssues++; else rawCode++;
                    if (Evaluation.grounded(refs,e.type(),e.ref(),e.lineStart(),e.lineEnd())) hits++;
                    else errors.merge(mismatch(e,refs),1,Integer::sum);
                }
            } catch (ModelOutputException invalid) {
                answers.add(new Answer(false,invalid.reason,null));
            }
        }
        if (result!=null) validated=decision(result);
        int retained=result==null?0:(int)result.evidence().stream().filter(e->"ISSUE".equals(e.type())).count();
        if (!answers.isEmpty() || result!=null)
            grounding=new Grounding(rawIssues,rawCode,hits,rawIssues+rawCode-hits,errors,
                    result==null?null:retained,result==null?null:result.evidence().size()-retained,unsupported);
        String fallback=result==null || !result.fallback()?null:result.notes().stream()
                .filter(n->"run".equals(n.field())).map(ValidatedResult.Note::code)
                .filter(FALLBACK::contains).findFirst().orElse("OTHER");
        Boolean repaired=null;
        if (repair && result!=null && !result.fallback()) repaired=true;
        if (repair && "INVALID_REPAIR".equals(fallback)) repaired=false;
        output=new Output(List.copyOf(answers),promptSeen?repair:null,repaired,
                result==null?null:result.fallback(),fallback,
                notes==null?null:notes.stream().limit(64).map(EvalDiagnostics::safeNote).toList());
    }

    private Attempt snapshot(int number) {
        return new Attempt(number,new Retrieval(issues.snapshot(optionsSeen,responseSeen,journalRead),
                code.snapshot(optionsSeen,responseSeen,journalRead),eligible,projected,canonical),grounding,output);
    }
}
