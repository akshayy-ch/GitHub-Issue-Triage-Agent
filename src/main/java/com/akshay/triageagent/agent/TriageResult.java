package com.akshay.triageagent.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public record TriageResult(List<String> labels, Integer duplicateOfIssue, String summary, String rationale,
                           String draftComment, Confidence confidence, boolean needsHumanTriage, List<Evidence> evidence) {
    public enum Confidence { LOW, MEDIUM, HIGH }
    public record Evidence(String type, String ref, Integer lineStart, Integer lineEnd) {}
    private static final Pattern ISSUE = Pattern.compile("(?i)(#|/issues/)([0-9]+)");
    private static final Pattern CODE = Pattern.compile("(?i)/blob/|(?:^|\\s)[\\w./-]+\\.[a-z0-9]{1,10}(?::\\d+|#L\\d+)");

    static TriageResult parse(String text, Set<String> allowed, Set<Integer> hits, Set<String> urls, Redactor redact) {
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
            if (!allowed.contains(label) || chosen.contains(label)) throw new ModelOutputException();
            chosen.add(label);
        }
        Integer number = null;
        if (!duplicate.isNull()) {
            if (!duplicate.isIntegralNumber() || !duplicate.canConvertToInt() || !hits.contains(duplicate.asInt())
                    || duplicate.asInt() < 1) throw new ModelOutputException();
            number = duplicate.asInt();
        }
        var refs = new ArrayList<Evidence>();
        for (var item : evidence) {
            Json.exact(item, "type", "ref", "lineStart", "lineEnd");
            String ref = Json.string(item.get("ref"), 10);
            if (!"ISSUE".equals(Json.string(item.get("type"), 5)) || !item.get("lineStart").isNull()
                    || !item.get("lineEnd").isNull() || !known(ref, hits)) throw new ModelOutputException();
            refs.add(new Evidence("ISSUE", ref, null, null));
        }
        Confidence confidence;
        try {
            confidence = Confidence.valueOf(Json.string(root.get("confidence"), 8));
        } catch (IllegalArgumentException ignored) {
            throw new ModelOutputException();
        }
        return new TriageResult(List.copyOf(chosen), number,
                prose(Json.string(root.get("summary"), 1500), hits, urls, redact),
                prose(Json.string(root.get("rationale"), 1500), hits, urls, redact),
                prose(Json.string(root.get("draftComment"), 4000), hits, urls, redact),
                confidence, root.get("needsHumanTriage").asBoolean(), List.copyOf(refs));
    }

    private static boolean known(String ref, Set<Integer> hits) {
        return hits.stream().anyMatch(n -> n > 0 && n.toString().equals(ref));
    }

    private static boolean referenceChar(char c) {
        return Character.isLetterOrDigit(c) || "./:_@%-+".indexOf(c) >= 0;
    }

    private static String prose(String value, Set<Integer> hits, Set<String> urls, Redactor redact) {
        if (value.isBlank() || CODE.matcher(value).find()) throw new ModelOutputException();
        var matcher = ISSUE.matcher(value);
        while (matcher.find()) {
            String number = matcher.group(2);
            if (!known(number, hits)) throw new ModelOutputException();
            int start = matcher.start();
            while (start > 0 && referenceChar(value.charAt(start - 1))) start--;
            String prefix = value.substring(start, matcher.start());
            if (prefix.isEmpty()) continue;
            String url = prefix.contains("://") ? prefix : "https://github.com/" + prefix;
            if (urls.stream().noneMatch(u -> u.equalsIgnoreCase(url + "/issues/" + number))) {
                throw new ModelOutputException();
            }
        }
        return redact.clean(value);
    }
}
