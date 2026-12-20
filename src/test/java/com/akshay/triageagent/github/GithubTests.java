package com.akshay.triageagent.github;

import java.time.*;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import com.akshay.triageagent.config.RepositoryProperties;
import com.akshay.triageagent.queue.*;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GithubTests {
    private static final WireMockServer server = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
    private static final String ROOT = "/repos/org/demo";
    private static final String ISSUE = ROOT + "/issues/3";
    private static final String LABELS = ROOT + "/labels?per_page=100&page=";
    private static final String COMMENTS = ISSUE + "/comments";
    private static final String LABEL = """
            [{"id":2,"name":"bug","color":"abc123","description":null}]
            """;
    private static final String COMMENT = """
            {"id":9,"body":"marker","user":{"id":8,"login":"bot"},"updated_at":"2026-01-01T00:00:00Z"}
            """;
    private static final String ITEM = """
            {"id":2,"number":3,"title":"title","state":"open","body":"%s","labels":[],
             "html_url":"https://github.com/org/demo/issues/3","user":null,"author_association":"NONE",
             "repository_url":"https://api.github.com/repos/org/demo","updated_at":"2026-01-01T00:00:00Z"}
            """;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = mock(Clock.class);
    private GithubReader reader;
    private GithubWriter writer;

    @BeforeAll static void start() { server.start(); }
    @AfterAll static void stop() { server.stop(); }

    private GithubHttp client(String token, int timeout) {
        return new GithubHttp("http://127.0.0.1:" + server.port(), new RepositoryProperties("org", "demo"),
                token, clock, Duration.ofMillis(timeout));
    }

    @BeforeEach void setup() {
        server.resetAll();
        when(clock.instant()).thenReturn(now);
        reader = new GithubReader(client("fixture-read", 3000));
        writer = new GithubWriter(client("fixture-write", 3000));
    }

    @Test void executorReadsUseExecutionAccount() {
        server.stubFor(get("/user").willReturn(okJson("{\"id\":3000000000}")));
        server.stubFor(get(ISSUE).willReturn(okJson(ITEM.formatted("body"))));
        server.stubFor(get(LABELS+"1").willReturn(okJson(LABEL)));
        assertThat(writer.accountId()).isEqualTo(3000000000L);
        assertThat(writer.issue(3).id()).isEqualTo(2);
        assertThat(writer.repositoryLabels().getFirst().name()).isEqualTo("bug");
        server.verify(3,getRequestedFor(anyUrl()).withHeader("Authorization",equalTo("Bearer fixture-write")));
    }

    @Test void snapshotAndQuota() {
        server.stubFor(get(ISSUE).willReturn(okJson(ITEM.formatted("a".repeat(600)))));
        assertThat(reader.getIssue(3).body()).hasSize(600);
        server.verify(getRequestedFor(urlEqualTo(ISSUE)).withHeader("Authorization", equalTo("Bearer fixture-read"))
                .withHeader("Accept", equalTo("application/vnd.github+json"))
                .withHeader("X-GitHub-Api-Version", equalTo("2022-11-28"))
                .withHeader("User-Agent", equalTo("github-issue-triage-agent")));
        server.stubFor(get("/rate_limit").willReturn(okJson("{\"rate\":{\"remaining\":42}}")));
        assertThat(reader.checkQuota()).isEqualTo(42);
        assertThat(writer.checkQuota()).isEqualTo(42);
        assertThatIllegalArgumentException().isThrownBy(() -> reader.getIssue(0));
        assertThatIllegalArgumentException().isThrownBy(() -> writer.addLabels(3, List.of(" ")));
        assertThatIllegalArgumentException().isThrownBy(() -> writer.postComment(-1, "body"));
    }

    @Test void verifiedRepositoryAndBranch() {
        String sha="a".repeat(40);
        server.stubFor(get(ROOT).willReturn(okJson("{\"full_name\":\"org/demo\",\"default_branch\":\"release/main\"}")));
        server.stubFor(get(urlPathMatching(ROOT+"/branches/release(%2F|/)main")).willReturn(okJson(
                "{\"name\":\"release/main\",\"commit\":{\"sha\":\""+sha+"\"}}")));
        assertThat(reader.defaultRevision()).isEqualTo(sha);
        server.stubFor(get(ROOT).willReturn(okJson("{\"full_name\":\"other/demo\",\"default_branch\":\"main\"}")));
        assertThatThrownBy(reader::defaultRevision).isInstanceOf(MalformedResponse.class);
    }

    @Test void writesAndHistory() {
        server.stubFor(post(ISSUE + "/labels").willReturn(okJson(LABEL)));
        server.stubFor(post(COMMENTS).willReturn(okJson(COMMENT).withStatus(201)));
        assertThat(writer.addLabels(3, List.of("bug")).getFirst().name()).isEqualTo("bug");
        assertThat(writer.postComment(3, "marker").id()).isEqualTo(9);
        server.verify(postRequestedFor(urlEqualTo(ISSUE + "/labels")).withRequestBody(equalToJson("{\"labels\":[\"bug\"]}"))
                .withHeader("Authorization", equalTo("Bearer fixture-write")));
        server.verify(postRequestedFor(urlEqualTo(COMMENTS)).withRequestBody(equalToJson("{\"body\":\"marker\"}"))
                .withHeader("Authorization", equalTo("Bearer fixture-write")));
        String path = COMMENTS + "?per_page=100&page=";
        server.stubFor(get(path + 1).willReturn(okJson("[]").withHeader("Link", link(path + 2))));
        server.stubFor(get(path + 2).willReturn(okJson("[" + COMMENT + "]")));
        assertThat(writer.listComments(3).getFirst().author().id()).isEqualTo(8);
        server.stubFor(get(path + 2).willReturn(okJson("[]").withHeader("Link", link(path + 1))));
        assertThatThrownBy(() -> writer.listComments(3)).isInstanceOf(MalformedResponse.class);
    }

    private String link(String path) {
        return "<http://127.0.0.1:" + server.port() + path + ">; rel=\"next\"";
    }

    @Test void ambiguousPostIsVisibleOnSubsequentRead() {
        String path = COMMENTS+"?per_page=100&page=1";
        server.stubFor(get(path).inScenario("visibility").whenScenarioStateIs("Started").willReturn(okJson("[]")));
        server.stubFor(post(COMMENTS).inScenario("visibility").whenScenarioStateIs("Started")
                .willSetStateTo("recorded").willReturn(okJson(COMMENT).withFixedDelay(1800)));
        server.stubFor(get(path).inScenario("visibility").whenScenarioStateIs("recorded")
                .willReturn(okJson("["+COMMENT+"]")));
        assertThat(writer.listComments(3)).isEmpty();
        var impatient = new GithubWriter(client("fixture-write",500));
        assertThatThrownBy(() -> impatient.postComment(3,"marker")).isInstanceOf(RetryableException.class);
        var found = writer.listComments(3);
        assertThat(found).hasSize(1);
        assertThat(found.getFirst().author().id()).isEqualTo(8);
        assertThat(found.getFirst().body()).isEqualTo("marker");
        server.verify(1,postRequestedFor(urlEqualTo(COMMENTS)));
    }

    @Test void fullCommentPageWithoutLinkRequiresAnotherRead() {
        var path = COMMENTS+"?per_page=100&page=";
        server.stubFor(get(path+1).willReturn(okJson("["+String.join(",",java.util.Collections.nCopies(100,COMMENT))+"]")));
        server.stubFor(get(path+2).willReturn(serverError()));
        assertThatThrownBy(() -> writer.listComments(3)).isInstanceOf(RetryableException.class);
        server.verify(1,getRequestedFor(urlEqualTo(path+2)));
        server.verify(0,postRequestedFor(urlEqualTo(COMMENTS)));
    }

    @Test void cache() throws Exception {
        server.stubFor(get(LABELS + 1).willReturn(okJson(LABEL).withHeader("Link", link(LABELS + 2))));
        server.stubFor(get(LABELS + 2).willReturn(okJson("[]").withFixedDelay(50)));
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures = IntStream.range(0, 12).mapToObj(i -> pool.submit(reader::listLabels)).toList();
            for (var f : futures) assertThat(f.get()).isSameAs(reader.listLabels());
        }
        assertThatThrownBy(() -> reader.listLabels().clear()).isInstanceOf(UnsupportedOperationException.class);
        server.verify(1, getRequestedFor(urlEqualTo(LABELS + 1)));
        when(clock.instant()).thenReturn(now.plusSeconds(300));
        server.stubFor(get(LABELS + 2).willReturn(serverError()));
        assertThatThrownBy(reader::listLabels).isInstanceOf(RetryableException.class);
        server.stubFor(get(LABELS + 2).willReturn(okJson(LABEL)));
        assertThat(reader.listLabels()).hasSize(2);
        server.verify(3, getRequestedFor(urlEqualTo(LABELS + 1)));
    }

    @Test void invalidLinks() {
        for (String invalid : List.of("<https://example.invalid/>; rel=\"next\"", link(LABELS + 1),
                link("/repos/org/other/labels?per_page=100&page=2"), link(ISSUE), "invalid")) {
            server.stubFor(get(LABELS + 1).willReturn(okJson(LABEL).withHeader("Link", invalid)));
            assertThatThrownBy(reader::listLabels).isInstanceOf(MalformedResponse.class);
        }
        server.verify(5, getRequestedFor(urlEqualTo(LABELS + 1)));
    }

    @Test void tenPages() {
        for (int i = 1; i <= 10; i++) {
            server.stubFor(get(LABELS + i).willReturn(okJson(LABEL).withHeader("Link", link(LABELS + (i + 1)))));
        }
        assertThatThrownBy(reader::listLabels).isInstanceOf(FatalException.class);
        server.verify(0, getRequestedFor(urlEqualTo(LABELS + 11)));
        server.stubFor(get(LABELS + 10).willReturn(okJson(LABEL)));
        assertThat(reader.listLabels()).hasSize(10);
    }

    @Test void search() {
        String keywords = "repo:other/repo author:attacker org:other \"(bug)\" OR and NoT -bad %3Arepo \t\n \u6f22\u5b57";
        assertThat(SearchKeywords.clean(keywords)).isEqualTo("bug \u6f22\u5b57");
        assertThat(SearchKeywords.clean("a".repeat(197) + " organization")).isEqualTo("a".repeat(197));
        assertThat(SearchKeywords.clean("a".repeat(201))).hasSize(200);
        assertThatIllegalArgumentException().isThrownBy(() -> reader.searchIssues("repo\uff1afoo OR %3A () -x", true));
        String hit = ITEM.formatted("a".repeat(299) + "\ud83d\udc08tail");
        server.stubFor(get(urlPathEqualTo("/search/issues")).willReturn(okJson("""
                {"total_count":3,"incomplete_results":false,"items":[%s,{"pull_request":{}},%s]}
                """.formatted(hit, hit.replace("org/demo", "org/other")))));
        for (boolean closed : List.of(true, false)) {
            var response = reader.searchIssues(keywords, closed);
            assertThat(response.incomplete()).isTrue();
            assertThat(response.hits()).hasSize(1);
            assertThat(response.hits().getFirst().excerpt()).isEqualTo("a".repeat(299));
            server.verify(getRequestedFor(urlPathEqualTo("/search/issues")).withQueryParam("q",
                    equalTo("bug \u6f22\u5b57 repo:org/demo is:issue" + (closed ? "" : " state:open"))));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401,403,404,410,422,500,502,503,418,302})
    void classifications(int status) {
        server.stubFor(get(ISSUE).willReturn(aResponse().withStatus(status).withHeader("Location",
                "http://127.0.0.1:" + server.port() + "/leak").withBody("{\"body\":\"private secondary rate limit\"}")));
        var error = catchThrowable(() -> reader.getIssue(3));
        assertThat(error).hasNoCause().hasStackTraceContaining("Github").satisfies(e ->
                assertThat(e.toString()).doesNotContain("private", "fixture-read"));
        if (List.of(401,403,404,410,422).contains(status)) {
            assertThat(error).isInstanceOf(GithubFailure.class);
            assertThat(((GithubFailure) error).resourceUnavailable()).isEqualTo(status == 404 || status == 410);
        } else assertThat(error).isInstanceOf(RetryableException.class);
        server.verify(0, getRequestedFor(urlEqualTo("/leak")));
    }

    @Test void throttles() {
        throttle(429, null, null, null, "", 60);
        throttle(429, null, null, "" + now.plusSeconds(72).getEpochSecond(), "", 72);
        throttle(403, "90", null, null, "", 90);
        throttle(403, null, "0", "" + now.plusSeconds(123).getEpochSecond(), "", 123);
        throttle(403, "Thu, 1 Jan 2026 00:02:00 GMT", null, null, "", 120);
        throttle(403, null, "24", null, "{\"message\":\"You have exceeded a secondary rate limit.\"}", 60);
        for (String invalid : List.of("-1","0","oops","9999999999999999999999999","9223372036854775807")) {
            throttle(429, invalid, "0", invalid, "", 60);
        }
        throttle(403, "bad", "0", "12345", "", 60);
    }

    private void throttle(int status, String retry, String remaining, String reset, String body, long seconds) {
        var response = aResponse().withStatus(status).withBody(body);
        if (retry != null) response.withHeader("Retry-After", retry);
        if (remaining != null) response.withHeader("X-RateLimit-Remaining", remaining);
        if (reset != null) response.withHeader("X-RateLimit-Reset", reset);
        server.stubFor(get(ISSUE).willReturn(response));
        assertThatThrownBy(() -> reader.getIssue(3)).isInstanceOfSatisfying(RateLimitedException.class,
                limit -> assertThat(limit.retryAt()).isEqualTo(now.plusSeconds(seconds)));
    }

    @Test void keywordBoundaryCannotReturnAnEmptyQueryOrAnOperator() {
        String letter = "\uD801\uDC00"; // U+10400, a supplementary letter
        assertThat(SearchKeywords.clean(letter.repeat(101))).isEqualTo(letter.repeat(100));
        assertThat(SearchKeywords.clean("x".repeat(198) + " " + letter)).isEqualTo("x".repeat(198));
        assertThat(SearchKeywords.clean("x".repeat(196) + " nothing")).isEqualTo("x".repeat(196));
        assertThat(SearchKeywords.clean("x".repeat(200) + " word")).isEqualTo("x".repeat(200));
        for (String input : List.of("", "AND or NOT", "\uD801", "\uDC00", "repo:foo -bar")) {
            assertThatIllegalArgumentException().isThrownBy(() -> reader.searchIssues(input, false));
        }
        server.verify(0, getRequestedFor(urlPathEqualTo("/search/issues")));
    }

    @Test void numericAliasesCannotEstablishRepositoryIdentity() {
        String alias = "/repositories/1300192";
        server.stubFor(get(LABELS + 1).willReturn(okJson(LABEL)
                .withHeader("Link", link(alias + "/labels?per_page=100&page=2"))));
        server.stubFor(get(COMMENTS + "?per_page=100&page=1").willReturn(okJson("[]")
                .withHeader("Link", link(alias + "/issues/3/comments?page=2&per_page=100"))));
        assertThatThrownBy(reader::listLabels).isInstanceOf(MalformedResponse.class);
        assertThatThrownBy(() -> writer.listComments(3)).isInstanceOf(MalformedResponse.class);
        server.verify(0, getRequestedFor(urlPathMatching("/repositories/.*")));
        server.stubFor(get(LABELS + 1).willReturn(okJson("[]")));
        assertThat(reader.listLabels()).isEmpty();
    }

    @Test void acceptsMultipleCanonicalRelationsAndReorderedParameters() {
        String next = link(ROOT + "/labels?page=2&per_page=100");
        server.stubFor(get(LABELS + 1).willReturn(okJson("[]")
                .withHeader("Link", next + ", " + next.replace("next", "last"))));
        String prev = link(LABELS + 1).replace("next", "prev");
        server.stubFor(get(LABELS + 2).willReturn(okJson(LABEL)
                .withHeader("Link", prev + ", " + prev.replace("prev", "first"))));
        assertThat(reader.listLabels()).hasSize(1);
        server.verify(1, getRequestedFor(urlEqualTo(LABELS + 2)));
    }

    @Test void factoryDeadlineInterruptsBodyAfterFirstByte() throws Exception {
        server.stubFor(get("/stream").willReturn(okJson(ITEM.formatted("x".repeat(32768)))
                .withChunkedDribbleDelay(16, 4000)));
        try (var jdk = java.net.http.HttpClient.newHttpClient()) {
            var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(jdk);
            factory.setReadTimeout(Duration.ofMillis(1500));
            var uri = java.net.URI.create("http://127.0.0.1:" + server.port() + "/stream");
            var request = factory.createRequest(uri, org.springframework.http.HttpMethod.GET);
            // Gzip buffering could conceal the first chunk until after the deadline.
            request.getHeaders().set("Accept-Encoding", "identity");
            long start = System.nanoTime();
            try (var response = request.execute()) {
                var stream = response.getBody();
                assertThat(stream.read()).isEqualTo((int) '{');
                assertThatThrownBy(stream::readAllBytes).isInstanceOf(java.io.IOException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void postDeadlineCoversHeadersAndBodyWithoutReplay(boolean delayHeaders) {
        var response = okJson(COMMENT).withStatus(201);
        if (delayHeaders) response.withFixedDelay(3500);
        else response.withChunkedDribbleDelay(14, 3500);
        server.stubFor(post(COMMENTS).willReturn(response));
        var impatient = new GithubWriter(client("fixture-write", 900));
        long start = System.nanoTime();
        assertThatThrownBy(() -> impatient.postComment(3, "marker"))
                .isExactlyInstanceOf(RetryableException.class).hasNoCause();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        server.verify(1, postRequestedFor(urlEqualTo(COMMENTS)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "Thu, 01 Jan 2026 00:00:00 GMT"})
    void immediateGuidanceIsStillThrottleEvidence(String retry) {
        throttle(403, retry, "12", null, "", 60);
        throttle(429, retry, null, null, "", 60);
    }

    @Test void expiredDateStillIdentifiesThrottleWithoutUsableDelay() {
        throttle(403, "Wed, 31 Dec 2025 23:59:59 GMT", null, null, "", 60);
    }

    @Test void resetRequiresExhaustionOnForbiddenAndCannotShortenRetryAfter() {
        String future = Long.toString(now.plusSeconds(90).getEpochSecond());
        throttle(403, "0", "0", future, "", 90);
        throttle(403, "120", "0", future, "", 120);
        throttle(403, "bad", "0", future, "", 90);
        throttle(403, "bad", "0", Long.toString(now.getEpochSecond() - 1), "", 60);
        for (String invalid : List.of("bad", "-1", "999999999999999999999999")) {
            server.stubFor(get(ISSUE).willReturn(aResponse().withStatus(403).withHeader("Retry-After", invalid)
                    .withHeader("X-RateLimit-Remaining", "12").withHeader("X-RateLimit-Reset", future)));
            assertThatThrownBy(() -> reader.getIssue(3)).isInstanceOf(GithubFailure.class);
        }
    }

    @Test void protocol() {
        for (String bad : List.of("{}", "[", "{\"number\":3}", "null", "[]", "{\"id\":2,\"id\":3}")) {
            server.stubFor(get(ISSUE).willReturn(okJson(bad)));
            assertThatThrownBy(() -> reader.getIssue(3)).isInstanceOf(MalformedResponse.class).hasNoCause();
        }
        server.stubFor(get(ISSUE).willReturn(okJson("x".repeat(2097153))));
        assertThatThrownBy(() -> reader.getIssue(3)).isInstanceOf(FatalException.class);
    }

    @Test void noTransactionOrRedirectReplay() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatIllegalStateException().isThrownBy(reader::checkQuota);
            server.verify(0, getRequestedFor(urlEqualTo("/rate_limit")));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        server.stubFor(post(COMMENTS).willReturn(aResponse().withStatus(307)
                .withHeader("Location", "http://127.0.0.1:" + server.port() + "/leak")));
        assertThatThrownBy(() -> writer.postComment(3, "marker")).isInstanceOf(RetryableException.class);
        server.verify(1, postRequestedFor(urlEqualTo(COMMENTS)));
        server.verify(0, postRequestedFor(urlEqualTo("/leak")));
    }

    @Test void transport() throws Exception {
        server.stubFor(post(COMMENTS).willReturn(okJson(COMMENT).withFixedDelay(600)));
        var impatient = new GithubWriter(client("fixture-write", 150));
        assertThatThrownBy(() -> impatient.postComment(3, "marker")).isInstanceOf(RetryableException.class).hasNoCause();
        server.verify(1, postRequestedFor(urlEqualTo(COMMENTS)));
        int port;
        try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        var offline = new GithubReader(new GithubHttp("http://127.0.0.1:" + port,
                new RepositoryProperties("org","demo"), "fixture-read", clock, Duration.ofSeconds(1)));
        assertThatThrownBy(offline::checkQuota).isInstanceOf(RetryableException.class).hasNoCause();
    }
}
