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
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;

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

    private Prompts pinned(String body) {
        return Prompts.build(issue("Parse",body,"open",new com.akshay.triageagent.github.GithubResponses.Author(
                42,"user","User"),"NONE"),List.of(),REDACT,LIMITS,PRICE,"c".repeat(40),List.of(),"fixture/test");
    }

    private Prompt collection(Prompts data,ToolCallback... tools) {
        var options=org.springframework.ai.google.genai.GoogleGenAiChatOptions.builder()
                .model(PRICE.model()).temperature(LIMITS.temperature().doubleValue())
                .maxOutputTokens(LIMITS.maxOutputTokens()).includeExtendedUsageMetadata(true)
                .toolCallbacks(tools).build();
        return new Prompt(List.of(new SystemMessage(
                data.system()+Prompts.mode(false,false)),
                new UserMessage(data.user())),options);
    }

    @Test void legacyBackslashPlanUnderstatesRealRequest() {
        var data=pinned("\\".repeat(2000));
        var run=context(job,60000);
        var prompt=collection(data,new SimilarIssues(mock(GithubReader.class),REDACT),new SearchCode());
        long history=Json.bytes(data.system())+Json.bytes(data.user())+1024+Json.bytes(Prompts.mode(false,false));
        long declared=history+Json.bytes(SimilarIssues.SCHEMA)+Json.bytes(SearchCode.SCHEMA)+512;
        assertThat(run.canCollectAndAnswer(declared,history)).isTrue();
        var reservation=run.reserve(declared);
        var attempt=new GeminiTransport.Invocation(run,reservation.input());
        assertThatThrownBy(()->transport.call(prompt,attempt)).isInstanceOfSatisfying(RunLimit.class,
                limit->assertThat(limit.integrityFailure()).isTrue());
        assertThat(attempt.sent.get()).isFalse();
        assertThat(attempt.over).isTrue();
        receipts(0);
        run.reconcile(reservation,null,attempt.sent.get(),attempt.status,0);
        verify(journal).reconcile(eq(reservation),argThat(o->o.disposition().equals("NOT_SENT")
                && o.cost().equals(reservation.cost())));

        // Measure exactly the same prompt separately against local WireMock with room to serialize it.
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY)));
        transport.call(prompt,new GeminiTransport.Invocation(context(job,60000),30000));
        receipts(1);
        int actual=SERVER.getAllServeEvents().getFirst().getRequest().getBody().length;
        System.out.printf("A1 legacy limit=%d actual=%d%n",reservation.input()-512,actual);
        assertThat(actual).isGreaterThan(reservation.input()-512);
    }

    @Test void backslashWitnessDowngradesBeforeSending() {
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY)));
        var run=context(job,60000);
        var result=new AgentLoop(transport,mock(GithubReader.class),REDACT).execute(run,pinned("\\".repeat(2000)));
        receipts(1);
        assertThat(result.fallback()).isFalse();
        var request=SERVER.getAllServeEvents().getFirst().getRequest();
        assertThat(Json.parse(request.getBodyAsString(),30000).has("tools")).isFalse();
        var captor=org.mockito.ArgumentCaptor.forClass(RunJournal.Reservation.class);
        verify(journal).reserve(captor.capture());
        var reservation=captor.getValue();
        System.out.printf("A1 final limit=%d actual=%d%n",reservation.input()-512,request.getBody().length);
        assertThat(request.getBody().length).isLessThanOrEqualTo(reservation.input()-512);
        assertThat(request.getBody().length).isLessThanOrEqualTo((reservation.input()-512)*4/5);
        verify(journal).reconcile(eq(reservation),argThat(o->o.disposition().equals("OBSERVED")));
        verify(journal,never()).tool(any());
    }
    @Test void noAffordableFinalRequest() {
        var reader=mock(GithubReader.class);
        var agent=new AgentLoop(transport,reader,REDACT);
        assertThatThrownBy(()->agent.execute(context(job,60000),pinned("\\".repeat(8000))))
                .isInstanceOfSatisfying(RunLimit.class,limit->{
                    assertThat(limit.reason()).isEqualTo("BUDGET");
                    assertThat(limit.integrityFailure()).isFalse();
                });
        receipts(0);
        verifyNoInteractions(journal,reader);
    }

    @ParameterizedTest @ValueSource(strings={"issues","code","both"})
    void serializedDeclarations(String selection) {
        var data=pinned("fixture");
        var tools=new ArrayList<ToolCallback>();
        if (!selection.equals("code")) tools.add(new SimilarIssues(mock(GithubReader.class),REDACT));
        if (!selection.equals("issues")) tools.add(new SearchCode());
        var run=context(job,60000);
        int declarations=GeminiWire.declarationBytes(tools);
        long planned=GeminiWire.promptBytes(data.system()+Prompts.mode(false,false),data.user())+declarations;
        var reservation=run.reserve(planned);
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY)));
        var invocation=new GeminiTransport.Invocation(run,reservation.input());
        var reply=transport.call(collection(data,tools.toArray(ToolCallback[]::new)),invocation);
        run.reconcile(reservation,reply,invocation.sent.get(),invocation.status,0);
        receipts(1);
        var request=SERVER.getAllServeEvents().getFirst().getRequest();
        var root=Json.parse(request.getBodyAsString(),30000);
        var nativeTools=root.get("tools");
        var functions=nativeTools.get(0).get("functionDeclarations");
        assertThat(functions.size()).isEqualTo(tools.size());
        for (var tool : tools) {
            var definition=tool.getToolDefinition();
            var actual=functions.valueStream().filter(f->definition.name().equals(f.get("name").asString()))
                    .findFirst().orElseThrow();
            assertThat(actual.get("description").asString()).isEqualTo(definition.description());
            assertThat(actual.get("parameters").get("properties").propertyNames())
                    .containsExactlyInAnyOrderElementsOf(Json.parse(definition.inputSchema(),2048)
                            .get("properties").propertyNames());
        }
        int serialized=Json.bytes(Json.encode(Map.of("tools",nativeTools)));
        System.out.printf("Sizing %s declarations=%d estimated=%d body=%d plan=%d%n",
                selection,serialized,declarations,request.getBody().length,planned);
        assertThat(serialized).isLessThanOrEqualTo(declarations);
        assertThat((long)request.getBody().length).isLessThanOrEqualTo(planned);
        verify(journal).reconcile(eq(reservation),argThat(o->o.disposition().equals("OBSERVED")));
    }

    private void verifySizing(String label,int turns) {
        receipts(turns);
        var reservations=org.mockito.ArgumentCaptor.forClass(RunJournal.Reservation.class);
        verify(journal,times(turns)).reserve(reservations.capture());
        var requests=SERVER.getAllServeEvents().reversed();
        for (int i=0;i<turns;i++) {
            var r=reservations.getAllValues().get(i);
            int size=requests.get(i).getRequest().getBody().length;
            System.out.printf("Sizing %s turn=%d limit=%d actual=%d%n",label,i+1,r.input()-512,size);
            assertThat(size).isLessThanOrEqualTo(r.input()-512);
            // Invert ceil(5 * bytes / 4) to check the plan before the independent safety margin.
            assertThat(size).isLessThanOrEqualTo((r.input()-512)*4/5);
            verify(journal).reconcile(eq(r),argThat(o->o.disposition().equals("OBSERVED") && o.cost().equals(r.cost())));
        }
    }

    @ParameterizedTest @ValueSource(strings={"quotes","controls","unicode"})
    void escapedTextAndRepair(String kind) {
        String body=switch(kind) {
            case "quotes" -> "\"".repeat(1450);
            case "controls" -> "\u0001\t\n\r".repeat(270);
            default -> "λ😃漢".repeat(380);
        };
        exchanges(List.of(Map.of("text","bad")));
        var result=new AgentLoop(transport,mock(GithubReader.class),REDACT).execute(context(job,60000),pinned(body));
        assertThat(result.fallback()).isFalse();
        verifySizing(kind,2);
        var last=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000);
        assertThat(last.has("tools")).isFalse();
        assertThat(last.get("contents").get(1).get("parts").get(0).get("text").asString())
                .isEqualTo(Prompts.repair(ModelOutputException.Reason.ANSWER_JSON));
    }

    @ParameterizedTest @ValueSource(ints={0,1})
    void maximumNativeReplay(int excess) {
        String id="\\".repeat(256);
        var part=new HashMap<>(function(SearchCode.NAME,id,Map.of("query","Parse")));
        part.put("thoughtSignature","YWJj");
        var thought=new HashMap<String,Object>(Map.of("thought",true,"text","x"));
        var parts=List.of(thought,part);
        var content=Map.of("role","model","parts",parts);
        int ceiling=RunContext.ARGUMENT+RunContext.TEXT+RunContext.ID+RunContext.METADATA;
        int initial=Json.bytes(Json.encode(content))+10*parts.size()+Json.bytes(Json.encode(id));
        thought.put("text","x".repeat(1+ceiling-initial+excess));
        exchanges(parts);
        if (excess>0) {
            assertThatThrownBy(()->invoke(context(job,60000))).isInstanceOfSatisfying(RunLimit.class,
                    e->assertThat(e.reason()).isEqualTo("BUDGET"));
            verifySizing("over-history",1);
            verify(journal,never()).tool(any());
            return;
        }
        assertThat(invoke(context(job,60000)).fallback()).isFalse();
        verifySizing("max-history",2);
        var contents=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000).get("contents");
        assertThat(contents.get(1)).isEqualTo(Json.parse(Json.encode(content),30000));
        assertThat(contents.get(2).get("parts").get(0).get("functionResponse").get("id").asString()).isEqualTo(id);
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

    private static Map<String,Object> function(String name, String id, Object args) {
        var call=new LinkedHashMap<String,Object>();
        call.put("name",name);
        if (id!=null) call.put("id",id);
        if (args!=null) call.put("args",args);
        return Map.of("functionCall",call);
    }

    private void exchanges(List<?> parts) {
        String first=BODY.replace(Json.encode(List.of(Map.of("text",RESULT))),Json.encode(parts));
        SERVER.stubFor(post(PATH).inScenario("native").whenScenarioStateIs("Started")
                .willReturn(okJson(first)).willSetStateTo("finish"));
        SERVER.stubFor(post(PATH).inScenario("native").whenScenarioStateIs("finish").willReturn(okJson(BODY)));
    }

    @ParameterizedTest
    @ValueSource(strings={"absent","valid","empty","space","control","long","missingArgs","emptyArgs",
            "badArgs","nullId","parallel","parallelAbsent","reasoning","signature","opaque","large"})
    void nativeBoundary(String scenario) {
        String id=switch(scenario) {
            case "absent","parallelAbsent" -> null;
            case "empty" -> "";
            case "space" -> " ";
            case "control" -> "a\u0001b";
            case "long" -> "x".repeat(257);
            default -> "native-id";
        };
        Object args=switch(scenario) {
            case "missingArgs" -> null;
            case "emptyArgs" -> Map.of();
            case "badArgs" -> Map.of("query",false);
            case "absent" -> Map.of("query","Parse");
            default -> Map.of("query","Parse","pathPrefix","");
        };
        var call=function("searchCode",id,args);
        List<?> parts=switch(scenario) {
            case "parallel","parallelAbsent" -> List.of(call,call);
            case "nullId" -> List.of(Map.of("functionCall",Json.parse(
                    "{\"name\":\"searchCode\",\"id\":null,\"args\":{\"query\":\"Parse\"}}",2048)));
            case "reasoning","large" -> List.of(Map.of("thought",true,"text",
                    scenario.equals("large")?"x".repeat(12000):"consider"),call);
            case "signature" -> List.of(Map.of("thoughtSignature","YWJj"),call);
            case "opaque" -> List.of(Map.of("executableCode",Map.of("language","PYTHON","code","fixture")),call);
            default -> List.of(Map.of("text","checking"),call);
        };
        exchanges(parts);
        if (Set.of("large","opaque","nullId").contains(scenario)) {
            var failure=assertThatThrownBy(()->invoke(context(job,60000)));
            if (scenario.equals("large")) {
                failure.isInstanceOfSatisfying(RunLimit.class,limit->assertThat(limit.reason()).isEqualTo("BUDGET"));
            } else {
                failure.isInstanceOfSatisfying(ProviderFailure.class,error->
                        assertThat(error.kind()).isEqualTo(ProviderFailure.Kind.PROVIDER_PROTOCOL));
            }
            verify(journal).reconcile(any(),any());
            receipts(1);
            verify(journal,never()).tool(any());
            return;
        }
        var result=invoke(context(job,60000));
        receipts(2);
        var contents=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000).get("contents");
        if (!Set.of("valid","reasoning","signature","absent").contains(scenario)) {
            verify(journal,never()).tool(any());
            assertThat(contents.size()).isEqualTo(2);
            assertThat(contents.get(1).get("role").asString()).isEqualTo("user");
            var request=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000);
            assertThat(request.has("tools")).isFalse();
            assertThat(request.get("generationConfig").get("responseMimeType").asString()).isEqualTo("application/json");
            assertThat(result.fallback()).isFalse();
            return;
        }
        verify(journal).tool(argThat(step->step.error().equals("CODE_UNAVAILABLE")));
        assertThat(result.fallback()).isFalse();
        assertThat(contents.get(0).get("role").asString()).isEqualTo("user");
        assertThat(contents.get(1).get("role").asString()).isEqualTo("model");
        var replay=contents.get(1).get("parts");
        if (scenario.equals("signature")) parts=List.of(Map.of("thoughtSignature","YWJj","text",""),call);
        assertThat(replay).isEqualTo(Json.parse(Json.encode(parts),20000));
        assertThat(contents.get(2).get("role").asString()).isEqualTo("user");
        var reply=contents.get(2).get("parts").get(0).get("functionResponse");
        assertThat(reply.get("name").asString()).isEqualTo("searchCode");
        if (id==null) assertThat(reply.has("id")).isFalse();
        else assertThat(reply.get("id").asString()).isEqualTo(id);
        assertThat(reply.get("response").get("error").asString()).isEqualTo("code search unavailable");
    }

    @Test void nativeObjectAndSignature() {
        var reader=mock(GithubReader.class);
        when(reader.searchIssues(anyString(),eq(false))).thenReturn(
                new com.akshay.triageagent.github.GithubResponses.Search(List.of(),false));
        var part=new HashMap<>(function(SimilarIssues.NAME,"one",Json.parse(ARGS,2048)));
        part.put("thoughtSignature","YWJj");
        exchanges(List.of(part));
        new AgentLoop(transport,reader,REDACT).execute(context(job,60000),prompts());
        receipts(2);
        var contents=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000).get("contents");
        assertThat(contents.get(1).get("parts").get(0)).isEqualTo(Json.parse(Json.encode(part),2048));
        var reply=contents.get(2).get("parts").get(0).get("functionResponse");
        assertThat(reply.get("name").asString()).isEqualTo(SimilarIssues.NAME);
        assertThat(reply.get("id").asString()).isEqualTo("one");
        assertThat(reply.get("response").get("hits")).isEqualTo(Json.parse("[]",10));
        verifySizing("object",2);
    }
    @Test void nativeArrayResponse() throws Exception {
        var handle=mock(com.akshay.triageagent.snapshot.RepositorySnapshotManager.Handle.class);
        when(handle.sha()).thenReturn("a".repeat(40));
        when(handle.search(eq("Parse"),eq(""),any())).thenReturn(List.of(
                new com.akshay.triageagent.snapshot.CodeIndex.Hit("A.java",1,1,"Parse")));
        var run=new RunContext(UUID.randomUUID(),job,LIMITS,PRICE,journal,handle,"org/project");
        exchanges(List.of(function(SearchCode.NAME,"code",Map.of("query","Parse"))));
        invoke(run);
        receipts(2);
        var contents=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000).get("contents");
        var reply=contents.get(2).get("parts").get(0).get("functionResponse");
        assertThat(reply.get("id").asString()).isEqualTo("code");
        verifySizing("array",2);
        assertThat(run.snippets).hasSize(1);
        assertThat(reply.get("response").get("result")).isEqualTo(Json.parse(Json.encode(run.snippets),4096));
    }
    @Test void pairedHistoryCannotCrossCorrelate() {
        var reader=mock(GithubReader.class);
        when(reader.searchIssues(anyString(),eq(false))).thenReturn(
                new com.akshay.triageagent.github.GithubResponses.Search(List.of(),false));
        var first=function(SimilarIssues.NAME,"first",Json.parse(ARGS,2048));
        var second=function(SearchCode.NAME,"second",Map.of("query","Parse"));
        String text=Json.encode(Map.of("text",RESULT));
        SERVER.stubFor(post(PATH).inScenario("pair").whenScenarioStateIs("Started")
                .willReturn(okJson(BODY.replace(text,Json.encode(first)))).willSetStateTo("second"));
        SERVER.stubFor(post(PATH).inScenario("pair").whenScenarioStateIs("second")
                .willReturn(okJson(BODY.replace(text,Json.encode(second)))).willSetStateTo("last"));
        SERVER.stubFor(post(PATH).inScenario("pair").whenScenarioStateIs("last").willReturn(okJson(BODY)));
        new AgentLoop(transport,reader,REDACT).execute(context(job,60000),prompts());
        receipts(3);
        var contents=Json.parse(SERVER.getAllServeEvents().getFirst().getRequest().getBodyAsString(),30000).get("contents");
        assertThat(contents.size()).isEqualTo(5);
        for (int index : List.of(1,3)) {
            var model=contents.get(index);
            var user=contents.get(index+1);
            assertThat(model.get("role").asString()).isEqualTo("model");
            assertThat(user.get("role").asString()).isEqualTo("user");
            var call=model.get("parts").get(0).get("functionCall");
            var reply=user.get("parts").get(0).get("functionResponse");
            assertThat(call.get("id").asString()).isEqualTo(index==1?"first":"second");
            assertThat(reply.get("id")).isEqualTo(call.get("id"));
            assertThat(reply.get("name")).isEqualTo(call.get("name"));
        }
    }

    @Test void unpairedResponseCannotTransmit() {
        var response=new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
                "unpaired",SearchCode.NAME,"[]");
        var wire=new GeminiWire();
        wire.expected=List.of(response);
        var body=Json.encode(Map.of("contents",List.of(
                Map.of("role","model","parts",List.of(function(SearchCode.NAME,"other",Map.of("query","x")))),
                Map.of("role","user","parts",List.of(Map.of("functionResponse",Map.of("name",SearchCode.NAME)))))));
        var request=new okhttp3.Request.Builder().url(SERVER.baseUrl()+PATH)
                .post(okhttp3.RequestBody.create(body,okhttp3.MediaType.get("application/json"))).build();
        assertThatThrownBy(()->wire.correlate(request,4096)).isInstanceOf(java.net.ProtocolException.class);
        assertThat(wire.correlationFailure).isTrue();
        receipts(0);

        var mismatched=new Prompt(List.of(new UserMessage("fixture"),
                request(SearchCode.NAME,"{\"query\":\"x\"}"),
                ToolResponseMessage.builder().responses(List.of(response)).build()));
        assertBlockedBeforeSend(mismatched,true);
    }
    @Test void independentSizeGuardRejectsBeforeSend() {
        assertBlockedBeforeSend(new Prompt("x".repeat(16000)),false);
    }

    // Perturb only the prompt after planning. The real transport, loop and reconciliation still run.
    private void assertBlockedBeforeSend(Prompt malformed,boolean mismatch) {
        var bridge=mock(GeminiTransport.class);
        when(bridge.call(any(),any())).thenAnswer(i->transport.call(malformed,i.getArgument(1)));
        var agent=new AgentLoop(bridge,mock(GithubReader.class),REDACT);
        var failure=assertThatThrownBy(()->agent.execute(context(job,60000),prompts()));
        if (mismatch) failure.isInstanceOfSatisfying(ProviderFailure.class,
                e->assertThat(e.kind()).isEqualTo(ProviderFailure.Kind.PROVIDER_PROTOCOL));
        else failure.isInstanceOfSatisfying(RunLimit.class,e->assertThat(e.integrityFailure()).isTrue());
        var capture=org.mockito.ArgumentCaptor.forClass(GeminiTransport.Invocation.class);
        verify(bridge).call(any(),capture.capture());
        var invocation=capture.getValue();
        assertThat(invocation.call.get()).isNotNull();
        assertThat(invocation.wire.correlationFailure).isEqualTo(mismatch);
        assertThat(invocation.over).isEqualTo(!mismatch);
        assertThat(invocation.sent.get()).isFalse();
        verify(journal).reserve(any());
        verify(journal).reconcile(any(),argThat(o->o.disposition().equals("NOT_SENT") && o.status()==null));
        verify(journal,never()).tool(any());
        receipts(0);
    }

    @Test void tooLarge() {
        SERVER.stubFor(post(PATH).willReturn(okJson(BODY+" ".repeat(262144))));
        assertThatThrownBy(() -> invoke(context(job,10000))).isInstanceOf(ProviderFailure.class);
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
