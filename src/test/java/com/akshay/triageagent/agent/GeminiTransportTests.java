package com.akshay.triageagent.agent;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import com.akshay.triageagent.config.GeminiProperties;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.queue.*;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.prompt.Prompt;

import static com.akshay.triageagent.agent.AgentFixtures.*;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GeminiTransportTests {
    private static final WireMockServer SERVER = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
    private static final String PATH = "/v1beta/models/" + GeminiProperties.MODEL + ":generateContent";
    private static final String BODY = """
            {"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":%s}]},"finishReason":"STOP"}],
             "modelVersion":"gemini-3.5-flash-lite",
             "usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":7,"totalTokenCount":19}}
            """.formatted(Json.encode(RESULT));
    private final RunJournal journal = mock(RunJournal.class);
    private final JobContext job = job();
    private GeminiTransport transport;

    @BeforeAll static void start() { SERVER.start(); }
    @AfterAll static void stop() { SERVER.stop(); }
    @BeforeEach void reset() {
        SERVER.resetAll();
        transport = new GeminiTransport("synthetic",SERVER.port());
        assertThat(SERVER.getAllServeEvents()).isEmpty();
    }
    @AfterEach void close() { transport.close(); }

    private RunContext context(JobContext owner, long duration) {
        return new RunContext(UUID.randomUUID(),owner,limits(6,10,Duration.ofMillis(duration),30000,16384),PRICE,journal);
    }

    private ValidatedResult invoke(RunContext context) {
        return new AgentLoop(transport,mock(GithubReader.class),REDACT).execute(context,prompts());
    }

    private void receipts(int expected) {
        SERVER.verify(expected,postRequestedFor(urlEqualTo(PATH)));
        assertThat(SERVER.getAllServeEvents()).hasSize(expected);
    }

    @Test void unownedModelCallCannotTransmit() throws ReflectiveOperationException {
        var field = GeminiTransport.class.getDeclaredField("model");
        field.setAccessible(true);
        var unowned = (org.springframework.ai.chat.model.ChatModel) field.get(transport);
        assertThatThrownBy(() -> unowned.call(new Prompt("fixture"))).isInstanceOf(RuntimeException.class);
        receipts(0);
    }

    @Test void oneSuccessfulExchangeAndNoReuse() {
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY)));
        assertThat(invoke(context(job,15000)).labels()).containsExactly("bug");
        receipts(1);
        var inv = new GeminiTransport.Invocation(context(job,5000),4000);
        transport.call(new Prompt("synthetic"),inv);
        assertThatThrownBy(() -> transport.call(new Prompt("again"),inv)).isInstanceOf(RuntimeException.class);
        receipts(2);
    }

    @ParameterizedTest @ValueSource(ints={401,403,404,429,503,500,307})
    void noReplayOnError(int status) {
        SERVER.stubFor(post(PATH).willReturn(aResponse().withStatus(status)
                .withHeader("Retry-After",status==429?"90":"0")
                .withHeader("Location","http://127.0.0.1:"+SERVER.port()+"/other")
                .withBody("fixture-private")));
        var error = catchThrowable(() -> invoke(context(job,10000)));
        assertThat(error).hasNoCause();
        if(status==429) assertThat(error).isInstanceOfSatisfying(RateLimitedException.class,
                e -> assertThat(e.retryAt()).isAfter(Instant.now().plusSeconds(75)));
        else if(status>=500) assertThat(error).isInstanceOf(RetryableException.class);
        else assertThat(error).isInstanceOf(FatalException.class);
        verify(journal).reconcile(any(),argThat(o -> o.status()==status && o.disposition().equals("UNCERTAIN")));
        receipts(1);
    }

    @Test void adapterPreservesOpaqueHistoryThroughManualDispatch() {
        var reader = mock(GithubReader.class);
        var opaque = Base64.getEncoder().encodeToString(UUID.randomUUID().toString()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var part = Json.encode(Map.of("thoughtSignature", opaque, "functionCall", Map.of(
                "id", "fixture", "name", "findSimilarIssues", "args", Map.of(
                        "keywords", "three synthetic keywords", "includeClosed", false))));
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY.replace(Json.encode(Map.of("text", RESULT)), part))));
        when(reader.searchIssues("three synthetic keywords", false)).thenAnswer(i -> {
            SERVER.stubFor(post(PATH).willReturn(okJson(BODY)));
            return new com.akshay.triageagent.github.GithubResponses.Search(List.of(), false);
        });
        new AgentLoop(transport, reader, REDACT).execute(context(job, 60000), prompts());
        verify(reader).searchIssues("three synthetic keywords", false);
        receipts(2);
        assertThat(SERVER.getAllServeEvents().stream().map(e -> e.getRequest().getBodyAsString())
                .anyMatch(s -> s.contains(opaque) && s.contains("functionResponse"))).isTrue();
    }

    @Test void tooLarge() {
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY+" ".repeat(262144))));
        assertThatThrownBy(() -> invoke(context(job,10000))).isInstanceOf(ModelOutputException.class);
        receipts(1);
    }

    @Test void closedPort() throws Exception {
        int port;
        try(var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){port=socket.getLocalPort();}
        try(var offline=new GeminiTransport("synthetic",port)){
            assertThatThrownBy(() -> new AgentLoop(offline,mock(GithubReader.class),REDACT)
                    .execute(context(job,5000),prompts())).isInstanceOf(RetryableException.class);
        }
        verify(journal).reconcile(any(),argThat(o -> o.disposition().equals("NOT_SENT")));
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void deadline(boolean headers) {
        var response=okJson(BODY);
        if(headers) response.withFixedDelay(4000);
        else response.withChunkedDribbleDelay(20,4000);
        SERVER.stubFor(post(PATH).willReturn(response));
        var context=context(job,900);
        assertThatThrownBy(() -> invoke(context)).isInstanceOfSatisfying(RunLimit.class,
                e -> assertThat(e.reason()).isEqualTo("DEADLINE"));
        assertThat(context.elapsed()).isLessThan(3000);
        receipts(1);
    }

    @Test void cancellationAndIsolation() throws Exception {
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY).withFixedDelay(1800)));
        try(var pool=Executors.newFixedThreadPool(2)){
            var first=pool.submit(() -> invoke(context(job,8000)));
            var second=pool.submit(() -> invoke(context(job(),8000)));
            for(int i=0;i<150 && SERVER.getAllServeEvents().size()<2;i++) Thread.sleep(10);
            job.cancellation().cancel();
            assertThatThrownBy(() -> first.get(1200,TimeUnit.MILLISECONDS)).hasCauseInstanceOf(LostLeaseException.class);
            assertThat(second.get(5,TimeUnit.SECONDS).labels()).containsExactly("bug");
            receipts(2);
        }
    }

    @Test void cancellationBeforeRegistration() {
        job.cancellation().cancel();
        assertThatThrownBy(() -> job.cancellation().register(() -> fail("unexpected callback")))
                .isInstanceOf(LostLeaseException.class);
        assertThatThrownBy(() -> invoke(context(job,5000))).isInstanceOf(LostLeaseException.class);
        receipts(0);
    }
}
