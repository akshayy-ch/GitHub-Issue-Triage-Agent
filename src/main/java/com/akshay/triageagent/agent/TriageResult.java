package com.akshay.triageagent.agent;

import java.util.ArrayList;
import java.util.List;

public record TriageResult(List<String> labels, Integer duplicateOfIssue, String summary, String rationale,
                           String draftComment, Confidence confidence, boolean needsHumanTriage, List<Evidence> evidence) {
    public enum Confidence { LOW, MEDIUM, HIGH }
    public record Evidence(String type, String ref, Integer lineStart, Integer lineEnd) {}
    static TriageResult parse(String text) {
        var root = Json.parse(text, 32768);
        Json.exact(root, "labels", "duplicateOfIssue", "summary", "rationale", "draftComment",
                "confidence", "needsHumanTriage", "evidence");
        var labels = root.get("labels");
        var evidence = root.get("evidence");
        var duplicate = root.get("duplicateOfIssue");
        if (!labels.isArray() || labels.size() > 20 || !evidence.isArray() || evidence.size() > 30
                || !root.get("needsHumanTriage").isBoolean()) throw new ModelOutputException();
        var chosen = new ArrayList<String>();
        for (var item : labels) {
            String label = Json.string(item, 50);
            chosen.add(label);
        }
        Integer number = null;
        if (!duplicate.isNull()) {
            if (!duplicate.isIntegralNumber() || !duplicate.canConvertToInt()) throw new ModelOutputException();
            number = duplicate.asInt();
        }
        var refs = new ArrayList<Evidence>();
        for (var item : evidence) {
            try {
                Json.exact(item, "type", "ref", "lineStart", "lineEnd");
                String type=Json.string(item.get("type"),5);
                if (!type.equals("ISSUE") && !type.equals("CODE")) throw new ModelOutputException();
                String ref=Json.string(item.get("ref"),type.equals("ISSUE")?10:240);
                refs.add(new Evidence(type,ref,line(item.get("lineStart")),line(item.get("lineEnd"))));
            } catch (ModelOutputException invalid) {
                throw new ModelOutputException(ModelOutputException.Reason.EVIDENCE_SHAPE);
            }
        }
        Confidence confidence;
        try {
            confidence = Confidence.valueOf(Json.string(root.get("confidence"), 8));
        } catch (IllegalArgumentException | ModelOutputException ignored) {
            throw new ModelOutputException(ModelOutputException.Reason.CONFIDENCE_INVALID);
        }
        return new TriageResult(List.copyOf(chosen), number,
                Json.string(root.get("summary"),1500),Json.string(root.get("rationale"),1500),
                Json.string(root.get("draftComment"),4000),confidence,root.get("needsHumanTriage").asBoolean(),
                List.copyOf(refs));
    }

    private static Integer line(tools.jackson.databind.JsonNode node) {
        if (node.isNull()) return null;
        if (!node.isIntegralNumber() || !node.canConvertToInt()) throw new ModelOutputException();
        return node.asInt();
    }
}
