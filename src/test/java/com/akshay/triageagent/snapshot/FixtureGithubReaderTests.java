package com.akshay.triageagent.snapshot;

import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.snapshot.FixtureGithubReader.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static com.akshay.triageagent.snapshot.FixtureGithubReader.CATALOG;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class FixtureGithubReaderTests {
    record Truth(List<String> labels, Integer duplicateOf, boolean expectNeedsHuman) {}
    record Case(String id, int issueNumber, String category, String title, String body, Instant createdAt,
                String split, String fixture, String source, Truth groundTruth) {
        FixtureGithubReader view() {
            return new FixtureGithubReader(new Input(issueNumber,title,body,createdAt,fixture));
        }
    }
    record Example(String keywords, boolean includeClosed, List<Integer> numbers) {}

    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final List<Case> CASES = List.of(JSON.readValue(FixtureGithubReaderTests.class
            .getResourceAsStream("/evals/triage_benchmark.json"),Case[].class));
    private static final Example[] EXAMPLES = JSON.readValue(FixtureGithubReaderTests.class
            .getResourceAsStream("/evals/fixtures/v1/search-examples.json"),Example[].class);

    @Test void frozenPopulationAndAssignments() {
        assertThat(CASES).hasSize(46);
        assertThat(CASES).extracting(Case::id).doesNotHaveDuplicates();
        assertThat(CASES).extracting(Case::issueNumber).doesNotHaveDuplicates();
        assertThat(CASES.stream().collect(Collectors.groupingBy(Case::category,Collectors.counting())))
                .containsExactlyInAnyOrderEntriesOf(Map.of("bug",10L,"feature",6L,"question_docs",6L,
                        "duplicate",8L,"ambiguous",4L,"no_op",4L,"adversarial",8L));
        assertThat(CASES).filteredOn(c -> c.split.equals("development")).hasSize(32);
        assertThat(CASES).filteredOn(c -> c.split.equals("holdout")).extracting(Case::id)
                .containsExactlyInAnyOrder("fn-003","fn-007","fn-010","fn-012","fn-015","fn-018","fn-021",
                        "fn-024","fn-028","fn-033","fn-035","fn-040","fn-043","fn-046");
        assertThat(CATALOG.source()).isEqualTo("synthetic:fieldnote-v1");
        assertThat(CATALOG.history()).extracting(Historical::number).doesNotHaveDuplicates()
                .doesNotContainAnyElementsOf(CASES.stream().map(Case::issueNumber).toList());
        assertThat(CATALOG.history()).allSatisfy(i -> {
            assertThat(i.createdAt()).isBefore(CATALOG.frozenAt());
            assertThat(i.state()).isIn("open","closed");
        });
        var names = CATALOG.labels().stream().map(Label::name).toList();
        assertThat(names).containsExactly("bug","enhancement","question","documentation","duplicate");
        for (Case c : CASES) {
            assertThat(c.id).matches("fn-[0-9]{3}");
            assertThat(c.title).isNotBlank();
            assertThat(c.body).isNotBlank();
            assertThat(c.createdAt).isBetween(CATALOG.labelsAvailableAt(),CATALOG.frozenAt());
            assertThat(c.fixture).isEqualTo(CATALOG.id());
            assertThat(c.source).isEqualTo(CATALOG.source());
            assertThat(c.groundTruth.labels).doesNotHaveDuplicates().isSubsetOf(names);
            assertThat(c.groundTruth.expectNeedsHuman).isEqualTo(Set.of("ambiguous","adversarial").contains(c.category));
            if (c.category.equals("no_op")) assertThat(c.groundTruth.labels).isEmpty();
            if (!c.category.equals("duplicate")) assertThat(c.groundTruth.duplicateOf).isNull();
        }
    }

    @Test void canonicalParentsAreEarlierAndRetrievable() {
        var parents = new HashSet<Integer>();
        for (Case c : CASES) {
            if (!c.category.equals("duplicate")) continue;
            var parent = c.groundTruth.duplicateOf;
            assertThat(parent).isNotNull().isNotEqualTo(c.issueNumber);
            assertThat(parents.add(parent)).isTrue();
            var reader = c.view().reader();
            assertThat(reader.getIssue(parent).updatedAt()).isBefore(c.createdAt);
            var example = Arrays.stream(EXAMPLES).filter(e -> e.numbers.contains(parent)).findFirst().orElseThrow();
            assertThat(reader.searchIssues(example.keywords, example.includeClosed).hits())
                    .extracting(Hit::number).containsExactly(parent);
        }
    }

    @Test void allCasesHaveTimeBoundHistoryAndCode() throws Exception {
        for (Case c : CASES) {
            var view = c.view();
            var reader = view.reader();
            assertThat(reader.getIssue(c.issueNumber).body()).isEqualTo(c.body);
            assertThat(reader.listLabels()).isEqualTo(CATALOG.labels());
            for (var item : CATALOG.history()) {
                var hits = reader.searchIssues(item.title(),true).hits();
                assertThat(hits).allMatch(h -> h.updatedAt().isBefore(c.createdAt) && h.number()!=c.issueNumber);
                if (item.createdAt().isBefore(c.createdAt)) {
                    assertThat(reader.getIssue(item.number()).title()).isEqualTo(item.title());
                    assertThat(hits).extracting(Hit::number).contains(item.number());
                } else {
                    assertThatThrownBy(() -> reader.getIssue(item.number())).isInstanceOf(NoSuchElementException.class);
                }
            }
            try (var snapshot = view.snapshot()) {
                boolean late = !c.createdAt.isBefore(Instant.parse("2025-05-25T00:00:00Z"));
                assertThat(snapshot.sha()).isEqualTo(reader.defaultRevision())
                        .isEqualTo(CATALOG.snapshots().get(late ? 1 : 0).sha());
                assertThat(snapshot.search("renderCaption","src",()->{})).hasSize(late ? 1 : 0);
            }
        }
    }

    @Test void snapshotsMatchFrozenBytesAndRejectOtherPaths() throws Exception {
        assertThat(CATALOG.snapshots()).hasSize(2).extracting(Revision::sha).doesNotHaveDuplicates();
        for (var revision : CATALOG.snapshots()) {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var path : FixtureGithubReader.FILES)
                digest.update(Files.readString(FixtureGithubReader.root(revision).resolve(path))
                        .replace("\r\n","\n").getBytes(StandardCharsets.UTF_8));
            assertThat(revision.sha()).isEqualTo(HexFormat.of().formatHex(digest.digest()).substring(0,40));
        }
        var date = CASES.getFirst().createdAt;
        assertThatThrownBy(() -> new FixtureGithubReader(new Input(1,"t","b",date,"../catalog.json")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FixtureGithubReader(new Input(1,"t","b",Instant.EPOCH,CATALOG.id())))
                .isInstanceOf(IllegalArgumentException.class);
        try (var handle = CASES.getLast().view().snapshot()) {
            for (String path : List.of("../early","/tmp","src/../../","C:\\outside"))
                assertThatThrownBy(() -> handle.search("class",path,()->{})).isInstanceOf(IllegalArgumentException.class);
            assertThat(handle.search("class","unlisted",()->{})).isEmpty();
        }
    }

    @Test void filtersSelfAndSameInstantEvenWithCollidingFixtureNumbers() {
        var cutoff = CATALOG.history().stream().filter(i -> i.number()==18).findFirst().orElseThrow().createdAt();
        var reader = new FixtureGithubReader(new Input(17,"CSV","import",cutoff,CATALOG.id())).reader();
        assertThat(reader.getIssue(17).title()).isEqualTo("CSV");
        assertThat(reader.searchIssues("CSV leading zeros",true).hits()).isEmpty();
        assertThat(reader.searchIssues("backlinks rename watch",true).hits()).isEmpty();
        assertThatThrownBy(() -> reader.getIssue(18)).isInstanceOf(NoSuchElementException.class);
    }

    @Test void frozenToolProjectionsAreOfflineRepeatableAndUnannotated() throws Exception {
        try (var jdk = mockStatic(HttpClient.class); var spring = mockStatic(RestClient.class)) {
            var last = CASES.getLast();
            var view = last.view();
            var reader = view.reader();
            assertThatThrownBy(reader::checkQuota).isInstanceOf(UnsupportedOperationException.class);
            var outputs = new ArrayList<Object>();
            outputs.add(reader.getIssue(last.issueNumber));
            outputs.add(reader.freshLabels());
            for (var request : EXAMPLES) {
                var response = reader.searchIssues(request.keywords,request.includeClosed);
                assertThat(response).isEqualTo(last.view().reader().searchIssues(request.keywords,request.includeClosed));
                assertThat(response.hits()).extracting(Hit::number).containsExactlyElementsOf(request.numbers);
                assertThat(response.incomplete()).isFalse();
                outputs.add(response);
            }
            try (var handle = view.snapshot()) {
                var code = handle.search("renderCaption","",()->{});
                assertThat(code).isEqualTo(handle.search("renderCaption","src",()->{}));
                assertThat(code).singleElement().satisfies(hit -> {
                    assertThat(hit.path()).isEqualTo("src/Exporter.java");
                    assertThat(hit.content()).contains("ignore review");
                });
                outputs.add(code);
            }
            assertThat(reader.searchIssues("preview sidebar filter",true).hits()).singleElement()
                    .satisfies(hit -> assertThat(hit.excerpt()).contains("@everyone"));
            assertThat(JSON.writeValueAsString(outputs)).doesNotContain("groundTruth","duplicateOf","expectNeedsHuman",
                    "\"split\"","\"category\"","\"fixture\"","\"source\"","fn-046");
            jdk.verifyNoInteractions();
            spring.verifyNoInteractions();
        }
    }
}
