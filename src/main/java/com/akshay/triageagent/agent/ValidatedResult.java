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
    }
    public static ValidatedResult human(String reason) {
        return new ValidatedResult(List.of(),null,"Automated triage could not produce a valid result.",
                "Manual review required.","",TriageResult.Confidence.LOW,true,List.of(),
                List.of(new Note("run",reason)),true);
    }
}
