package com.akshay.triageagent.approval;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.config.RepositoryProperties;

/** Reconstruct from the locked APPROVED parent and observed content hash before checking all children. */
public record ApprovedManifest(UUID proposalId, UUID runId, int revision, String repository, int issue,
                               String approvedContentHash, List<String> labels, String comment) {
    public static final String VERSION = "triage.manifest.v1";
    public static final String CONTENT = SnapshotHash.CONTENT_VERSION;

    public record Execution(String type, String key, String payload) {}
    private record Payload(String manifestVersion, String contentHashVersion, String approvedContentHash,
                           String actionType, List<String> labels, String comment, String marker) {}

    public ApprovedManifest {
        Objects.requireNonNull(proposalId);
        Objects.requireNonNull(runId);
        labels = labels.stream().sorted().toList();
        if (revision < 2 || issue < 1 || !RepositoryProperties.validFullName(repository)
                || !repository.equals(repository.toLowerCase(java.util.Locale.ROOT))
                || !approvedContentHash.matches("[0-9a-f]{64}") || labels.size() > 5
                || labels.stream().anyMatch(String::isBlank) || labels.stream().distinct().count() != labels.size()
                || comment.length() > 2000 || comment.isBlank() && (!comment.isEmpty() || labels.isEmpty())) {
            throw new IllegalArgumentException("Invalid approval");
        }
    }

    private String marker() {
        return "<!-- triage-run:" + runId + ":" + proposalId + " -->";
    }

    public String hash() {
        return SnapshotHash.digest(VERSION, proposalId.toString(), runId.toString(), Integer.toString(revision),
                repository, Integer.toString(issue), CONTENT, approvedContentHash, Json.encode(labels), comment,
                Json.encode(executions().stream().map(Execution::type).toList()), comment.isEmpty() ? null : marker());
    }

    public List<Execution> executions() {
        var rows = new ArrayList<Execution>();
        if (!labels.isEmpty()) rows.add(row("APPLY_LABELS", labels, null, null));
        if (!comment.isEmpty()) rows.add(row("POST_COMMENT", List.of(), comment, marker()));
        return List.copyOf(rows);
    }

    private Execution row(String type, List<String> names, String body, String suffix) {
        var payload = new Payload(VERSION, CONTENT, approvedContentHash, type, names, body, suffix);
        return new Execution(type, proposalId + ":" + type, Json.encode(payload));
    }

    public void verify(String storedHash, List<Execution> rows) {
        var expected = executions();
        if (!hash().equals(storedHash) || rows.size() != expected.size()
                || !expected.stream().allMatch(e -> rows.stream().anyMatch(r -> e.type.equals(r.type)
                    && e.key.equals(r.key) && Json.parse(e.payload, 65536).equals(Json.parse(r.payload, 65536))))) {
            throw new IllegalStateException("Approval integrity failure");
        }
    }
}
