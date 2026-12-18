package com.akshay.triageagent.agent;

import java.util.*;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import static com.akshay.triageagent.agent.ValidatedResult.*;

final class OutputValidator implements DraftSanitizer.References {
    private final RunContext run;
    private final DraftSanitizer sanitizer;
    private final List<Note> notes=new ArrayList<>();

    OutputValidator(RunContext run,String repo,Redactor redactor) {
        this.run=run;
        sanitizer=new DraftSanitizer(repo,redactor::clean);
    }

    @Override public String sha() { return run.snapshot==null?null:run.snapshot.sha(); }
    @Override public boolean issue(String ref) {
        return run.evidence.stream().anyMatch(n -> n>0 && !n.equals(run.job.issueNumber()) && n.toString().equals(ref));
    }
    @Override public boolean code(String path,String start,String end) {
        if (sha()==null) return false;
        try {
            int first=start==null?0:Integer.parseInt(start);
            int last=end==null?first:Integer.parseInt(end);
            return run.snippets.stream().anyMatch(s -> path.equals(s.path()) && sha().equals(s.commitSha())
                    && (start==null || first>=s.lineStart() && first<=last && last<=s.lineEnd()));
        } catch (NumberFormatException invalid) { return false; }
    }

    private void note(String field,String code) {
        if (notes.size()<64) notes.add(new Note(field,code));
    }

    private String prose(String field,String input,int limit) {
        String safe=sanitizer.sanitize(input,this);
        if (safe.length()>limit) {
            int cut=limit;
            if (Character.isHighSurrogate(safe.charAt(cut-1))) cut--;
            if (field.equals("draft")) {
                int sentence=safe.lastIndexOf(". ",cut-1);
                if (sentence>=0) cut=sentence+1;
            }
            if (!Character.isWhitespace(safe.charAt(cut))) {
                int start=cut,finish=cut;
                while (start>0 && !Character.isWhitespace(safe.charAt(start-1))) start--;
                while (finish<safe.length() && !Character.isWhitespace(safe.charAt(finish))) finish++;
                String token=safe.substring(start,finish);
                if (!token.matches("\\p{L}++") || run.snippets.stream().anyMatch(hit->hit.path().equals(token)))
                    cut=start;
            }
            String prefix=safe.substring(0,cut).stripTrailing().replaceFirst("(?i)\\bissue$","").stripTrailing();
            safe=prefix.equals(sanitizer.sanitize(prefix,this))?prefix:"";
        }
        if (!safe.equals(input)) note(field,"SANITIZED_OR_TRUNCATED");
        return safe;
    }

    ValidatedResult validate(TriageResult raw,Set<String> allowed,List<List<String>> groups) {
        var labels=new ArrayList<String>();
        for (String input : raw.labels()) {
            var matches=allowed.stream().filter(input.strip()::equalsIgnoreCase).toList();
            if (matches.size()!=1) { note("labels","UNKNOWN_OR_AMBIGUOUS"); continue; }
            String label=matches.getFirst();
            if (labels.contains(label)) { note("labels","DUPLICATE"); continue; }
            if (groups.stream().anyMatch(g -> g.stream().anyMatch(label::equalsIgnoreCase)
                    && labels.stream().anyMatch(l -> g.stream().anyMatch(l::equalsIgnoreCase)))) {
                note("labels","EXCLUSIVE");
                continue;
            }
            if (labels.size()==5) { note("labels","LIMIT"); continue; }
            if (!label.equals(input)) note("labels","CANONICALIZED");
            labels.add(label);
        }
        boolean human=raw.needsHumanTriage() || !raw.labels().isEmpty() && labels.isEmpty();
        Integer duplicate=raw.duplicateOfIssue();
        if (duplicate!=null && (raw.confidence()==TriageResult.Confidence.LOW || !issue(duplicate.toString()))) {
            duplicate=null;
            note("duplicateOfIssue","UNVERIFIED_OR_LOW");
        }
        var evidence=new LinkedHashSet<Evidence>();
        for (var e : raw.evidence()) {
            boolean source=e.type().equals("CODE");
            boolean valid=source ? e.lineStart()!=null && e.lineEnd()!=null
                    && code(e.ref(),e.lineStart().toString(),e.lineEnd().toString())
                    : e.lineStart()==null && e.lineEnd()==null && issue(e.ref());
            if (valid) evidence.add(new Evidence(e.type(),e.ref(),e.lineStart(),e.lineEnd(),source?sha():null));
            else note("evidence","UNGROUNDED");
        }
        String summary=prose("summary",raw.summary(),600);
        String rationale=prose("rationale",raw.rationale(),600);
        String draft=prose("draft",raw.draftComment(),2000);
        if (summary.isBlank()) throw new ModelOutputException(ModelOutputException.Reason.SUMMARY_EMPTY);
        if (rationale.isBlank()) throw new ModelOutputException(ModelOutputException.Reason.RATIONALE_EMPTY);
        if (draft.isBlank() && !human) throw new ModelOutputException(ModelOutputException.Reason.DRAFT_EMPTY);
        return new ValidatedResult(labels,duplicate,summary,rationale,draft,raw.confidence(),human,
                List.copyOf(evidence),notes,false);
    }
}
