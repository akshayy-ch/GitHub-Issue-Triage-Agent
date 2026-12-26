package com.akshay.triageagent.snapshot;

import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.github.SearchKeywords;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

import static org.mockito.Mockito.mock;

/** Offline, case-bound views of the final production reader and snapshot handle. */
public final class FixtureGithubReader {
    public record Input(int number, String title, String body, Instant createdAt, String fixture) {}
    record Historical(int number, Instant createdAt, String state, String title, String body) {}
    record Revision(String folder, Instant availableAt, String sha) {}
    record Catalog(String id, String repository, String source, Instant frozenAt, Instant labelsAvailableAt,
                   List<Label> labels, List<Historical> history, List<Revision> snapshots) {}

    static final List<String> FILES = List.of("src/Exporter.java", "src/WatchFilter.java");
    static final Catalog CATALOG = JsonMapper.builder().build().readValue(
            resource("/evals/fixtures/v1/catalog.json").toFile(), Catalog.class);
    private final Issue current;
    private final List<Historical> history;
    private final Revision revision;
    private final List<Label> labels;
    // Pre-projection observations only. Never expose the text of a search through diagnostics.
    private List<Integer> issueMatches;
    private Boolean incomplete;
    private Integer codeMatches;
    public List<Integer> issueMatches() { return issueMatches; }
    public Boolean incomplete() { return incomplete; }
    public Integer codeMatches() { return codeMatches; }

    public FixtureGithubReader(Input input) {
        if (!CATALOG.id.equals(input.fixture) || input.createdAt.isBefore(CATALOG.labelsAvailableAt)
                || input.createdAt.isAfter(CATALOG.frozenAt) || input.number <= 0)
            throw new IllegalArgumentException("Unknown fixture or unsupported issue date");
        current = issue(input.number, input.title, input.body, "open", input.createdAt);
        labels = List.copyOf(CATALOG.labels);
        if (labels.size() > 1000) throw new IllegalStateException("Label pagination limit");
        history = CATALOG.history.stream()
                .filter(i -> i.number != input.number && i.createdAt.isBefore(input.createdAt))
                .sorted(Comparator.comparing(Historical::createdAt).reversed().thenComparingInt(Historical::number))
                .toList();
        revision = CATALOG.snapshots.stream().filter(s -> !s.availableAt.isAfter(input.createdAt))
                .max(Comparator.comparing(Revision::availableAt)).orElseThrow(IllegalArgumentException::new);
    }

    private static Path resource(String name) {
        var url = Objects.requireNonNull(FixtureGithubReader.class.getResource(name));
        if (!"file".equals(url.getProtocol())) throw new IllegalStateException("Exploded test resources required");
        try {
            return Path.of(url.toURI()).toRealPath();
        } catch (IOException | java.net.URISyntaxException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static Path root(Revision revision) {
        return switch (revision.folder) {
            case "early" -> resource("/evals/fixtures/v1/early/");
            case "late" -> resource("/evals/fixtures/v1/late/");
            default -> throw new IllegalArgumentException("Unknown code fixture");
        };
    }

    private static String url(int number) {
        return "https://github.com/" + CATALOG.repository + "/issues/" + number;
    }

    private static Issue issue(int number, String title, String body, String state, Instant time) {
        return new Issue(number, number, title, body, state, time, new Author(1,"fixture-user","User"),
                "NONE", List.of(), url(number));
    }

    private Issue getIssue(int number) {
        if (number == current.number()) return current;
        return history.stream().filter(i -> i.number == number)
                .map(i -> issue(i.number, i.title, i.body, i.state, i.createdAt))
                .findFirst().orElseThrow();
    }

    private Search search(String keywords, boolean includeClosed) {
        var terms = SearchKeywords.clean(keywords).toLowerCase(Locale.ROOT).split(" ");
        var hits = new ArrayList<Hit>();
        for (var item : history) {
            if (!includeClosed && !item.state.equals("open")) continue;
            String text = (item.title + " " + item.body).toLowerCase(Locale.ROOT);
            if (!Arrays.stream(terms).allMatch(text::contains)) continue;
            if (hits.size() == 100) return new Search(List.copyOf(hits), true);
            hits.add(new Hit(item.number, item.number, item.title, item.state, url(item.number),
                    SearchKeywords.clip(item.body, 300), item.createdAt));
        }
        return new Search(List.copyOf(hits), false);
    }

    public GithubReader reader() {
        return mock(GithubReader.class, call -> switch (call.getMethod().getName()) {
            case "repository" -> CATALOG.repository;
            case "defaultRevision" -> revision.sha;
            case "listLabels", "freshLabels" -> labels;
            case "getIssue" -> getIssue(call.getArgument(0));
            case "searchIssues" -> {
                var found=search(call.getArgument(0),call.getArgument(1));
                issueMatches=found.hits().stream().map(Hit::number).toList();
                incomplete=found.incomplete();
                yield found;
            }
            default -> throw new UnsupportedOperationException("Not a frozen read");
        });
    }

    public RepositorySnapshotManager.Handle snapshot() {
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        return mock(RepositorySnapshotManager.Handle.class, call -> switch (call.getMethod().getName()) {
            case "sha" -> revision.sha;
            case "close" -> { closed.set(true); yield null; }
            case "search" -> {
                if (closed.get()) throw new IOException("Released fixture");
                String prefix = call.getArgument(1);
                if (!prefix.isEmpty() && !RepositoryPaths.valid(prefix)) throw new IllegalArgumentException();
                if (!prefix.isEmpty() && !prefix.equals("src")) {
                    codeMatches=0;
                    yield List.of();
                }
                var found=CodeIndex.search(root(revision), FILES, call.getArgument(0), prefix, call.getArgument(2));
                codeMatches=found.size();
                yield found;
            }
            default -> throw new UnsupportedOperationException("Not a snapshot operation");
        });
    }
}
