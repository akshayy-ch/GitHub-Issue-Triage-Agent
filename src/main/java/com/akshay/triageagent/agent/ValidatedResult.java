package com.akshay.triageagent.agent;

import java.util.List;

public record ValidatedResult(List<String> labels,Integer duplicateOfIssue,String summary,String rationale,
                              String draftComment,TriageResult.Confidence confidence,boolean needsHumanTriage,
                              List<Evidence> evidence,List<Note> notes,boolean fallback) {
    public record Evidence(String type,String ref,Integer lineStart,Integer lineEnd,String commitSha) {}
    public record Note(String field,String code) {
        public Note {
            if (code.length()>160) throw new IllegalArgumentException();
        }
    }
    public ValidatedResult {
        labels=List.copyOf(labels);
        evidence=List.copyOf(evidence);
        notes=List.copyOf(notes);
        if (confidence==null || labels.size()>5 || labels.stream().distinct().count()!=labels.size()
                || evidence.size()>30 || notes.size()>64 || summary.isBlank() || summary.length()>600
                || rationale.isBlank() || rationale.length()>600 || draftComment.length()>2000
                || !needsHumanTriage && draftComment.isBlank()
                || duplicateOfIssue!=null && (duplicateOfIssue<=0 || confidence==TriageResult.Confidence.LOW)
                || fallback && (!needsHumanTriage || confidence!=TriageResult.Confidence.LOW
                    || !draftComment.isEmpty() || !labels.isEmpty() || !evidence.isEmpty()))
            throw new IllegalArgumentException("Invalid result invariant");
    }
    public static ValidatedResult human(String reason) {
        return new ValidatedResult(List.of(),null,"Automated triage could not produce a valid result.",
                "Manual review required.","",TriageResult.Confidence.LOW,true,List.of(),
                List.of(new Note("run",reason)),true);
    }
}
