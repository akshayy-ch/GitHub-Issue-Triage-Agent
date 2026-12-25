package com.akshay.triageagent.approval;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.akshay.triageagent.PostgresFixture;
import com.akshay.triageagent.agent.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.*;
import com.akshay.triageagent.queue.*;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.*;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class M9OperationsIT {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16.16")
            .withPassword(UUID.randomUUID().toString()).withReuse(false);

    @Test void demonstration(CapturedOutput logs) throws Exception {
        exercise(DB,PostgresFixture.newDatabase(DB),DB.getPassword());
        assertThat(logs.getAll()).contains("\"issueNumber\":1","\"event\":\"job_claim\"","\"event\":\"run_started\"",
                "\"event\":\"approved\"","\"executionId\"","\"event\":\"event=outcome","\"proposalId\"")
                .doesNotContain("body-canary","synthetic-executor");
    }

    private static void await(BooleanSupplier ready) throws Exception {
        long end=System.nanoTime()+Duration.ofSeconds(80).toNanos();
        while (!ready.getAsBoolean()) {
            if (System.nanoTime()>end) fail("M9 demonstration deadline");
            Thread.sleep(250);
        }
    }

    static void exercise(PostgreSQLContainer postgres,String url,String password) throws Exception {
        String secret=UUID.randomUUID().toString(),operator=UUID.randomUUID().toString();
        String[] repo={"--triage.github.repository.owner=fixture","--triage.github.repository.name=test"};
        var api=PostgresFixture.application(postgres,url,RuntimeRole.API,password,secret,Map.of(
                "TRIAGE_OPERATOR_PASSWORD",operator,"TRIAGE_OPERATIONS_PROBE","true",
                "TRIAGE_OPERATIONS_EXPECTED_WORKERS","1","TRIAGE_OPERATIONS_EXPECTED_EXECUTORS","1"));
        var worker=PostgresFixture.application(postgres,url,RuntimeRole.WORKER,password,null,Map.of(
                "TRIAGE_WORKER_ENABLED","true","TRIAGE_OPERATIONS_PROBE","true"));
        var executor=PostgresFixture.application(postgres,url,RuntimeRole.EXECUTOR,password,null,Map.of(
                "GITHUB_EXECUTION_TOKEN","synthetic-executor","TRIAGE_EXECUTOR_ENABLED","true",
                "TRIAGE_EXECUTOR_ACCOUNT_ID","20"));
        var reader=mock(GithubReader.class);
        when(reader.repository()).thenReturn("fixture/test");
        when(reader.checkQuota()).thenReturn(70L);
        when(reader.getIssue(1)).thenReturn(AgentFixtures.open());
        when(reader.listLabels()).thenReturn(List.of(AgentFixtures.LABEL));
        for (var app:List.of(api,worker)) app.addInitializers(ctx ->
                ((GenericApplicationContext)ctx).registerBean("demoReader",GithubReader.class,()->reader,b->b.setPrimary(true)));
        worker.addInitializers(ctx -> ((GenericApplicationContext)ctx).registerBean("demoProcessor",TriageProcessor.class,
                () -> DemoProcessor.create(ctx,reader),b->b.setPrimary(true)));
        var server=new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        executor.addInitializers(ctx -> ((GenericApplicationContext)ctx).registerBean("demoWriter",GithubWriter.class,
                () -> LoopbackWriter.create(server.port(),new RepositoryProperties("fixture","test")),b->b.setPrimary(true)));
        try (var a=api.run(repo);var w=worker.run(repo);var http=HttpClient.newHttpClient()) {
            var db=a.getBean(JdbcTemplate.class);
            String base="http://127.0.0.1:"+a.getEnvironment().getRequiredProperty("local.server.port");
            String management="http://127.0.0.1:"+a.getEnvironment().getRequiredProperty("local.management.port")+"/actuator/";
            byte[] body="""
                    {"action":"opened","repository":{"full_name":"fixture/test"},"sender":{"login":"human"},
                     "issue":{"number":1,"body":"body-canary","updated_at":"2026-01-01T00:00:00Z"}}
                    """.getBytes(StandardCharsets.UTF_8);
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            var request=HttpRequest.newBuilder(URI.create(base+"/webhooks/github"))
                    .header("Content-Type","application/json").header("X-GitHub-Event","issues")
                    .header("X-GitHub-Delivery",UUID.randomUUID().toString())
                    .header("X-Hub-Signature-256","sha256="+HexFormat.of().formatHex(mac.doFinal(body)))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            assertThat(http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
            await(() -> db.queryForObject("SELECT count(*) FROM proposed_actions",Integer.class)==1);
            var review=a.getBean(ReviewStore.class);
            UUID id=db.queryForObject("SELECT id FROM proposed_actions",UUID.class);
            var p=review.read("fixture/test",id,false);
            review.approve(p,new Reviewers.Reviewer(42,"user"),AgentFixtures.open(),
                    new Confirmations.Selection(List.of("bug"),"Check"),null);
            String comment="Check\n\n<!-- triage-run:"+p.run()+":"+id+" -->";
            String issue="/repos/fixture/test/issues/1";
            String labels="[{\"id\":1,\"name\":\"bug\",\"color\":\"abcdef\",\"description\":null}]";
            server.stubFor(get("/user").willReturn(okJson("{\"id\":20}")));
            server.stubFor(get(issue).willReturn(okJson("""
                    {"id":10,"number":1,"title":"A title","body":"body","state":"open","labels":[],
                     "user":{"id":42,"login":"user","type":"User"},"author_association":"NONE",
                     "updated_at":"2026-01-01T00:00:00Z","html_url":"https://github.com/fixture/test/issues/1"}
                    """)));
            server.stubFor(get(issue+"/comments?per_page=100&page=1").willReturn(okJson("[]")));
            server.stubFor(get("/repos/fixture/test/labels?per_page=100&page=1").willReturn(okJson(labels)));
            server.stubFor(post(issue+"/labels").willReturn(okJson(labels)));
            server.stubFor(post(issue+"/comments").willReturn(okJson(Json.encode(Map.of("id",9,"body",comment,
                    "user",Map.of("id",20,"login","executor"),"updated_at","2026-01-01T00:00:00Z")))));
            try (var e=executor.run(repo)) {
                assertThat(e.getEnvironment().getProperty("local.server.port")).isNull();
                assertThat(w.getEnvironment().getProperty("local.server.port")).isNull();
                await(() -> "EXECUTED".equals(db.queryForObject("SELECT approval_status FROM proposed_actions",String.class)));
                server.verify(2,postRequestedFor(anyUrl()));
                String basic="Basic "+Base64.getEncoder().encodeToString(("operator:"+operator).getBytes(StandardCharsets.UTF_8));
                var index=HttpRequest.newBuilder(URI.create(management+"metrics"));
                assertThat(http.send(HttpRequest.newBuilder(URI.create(base+"/actuator/metrics"))
                        .header("Authorization",basic).build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
                assertThat(http.send(HttpRequest.newBuilder(URI.create(management+"metrics"))
                        .header("Authorization",basic).POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
                assertThat(http.send(HttpRequest.newBuilder(URI.create(management+"env"))
                        .header("Authorization",basic).build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
                assertThat(http.send(HttpRequest.newBuilder(URI.create(management+"metrics"))
                        .header("Authorization","Basic "+Base64.getEncoder().encodeToString("operator:wrong".getBytes(StandardCharsets.UTF_8)))
                        .build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
                assertThat(http.send(index.build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
                var response=http.send(index.header("Authorization",basic).build(),HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                var names=List.of("triage.queue.depth","triage.queue.oldest_pending_seconds","triage.jobs.dead_letter",
                        "triage.runs","triage.run.latency","triage.tokens","triage.cost.usd","triage.tool.calls",
                        "triage.approvals","triage.draft.edited","executor.actions","executor.queue.oldest_pending_seconds",
                        "github.rate_limit.remaining");
                for (String name:names) assertThat(response.body()).contains("\""+name+"\"");
                System.out.println("Authenticated metrics index verified "+names);
                await(() -> a.getBean(io.micrometer.core.instrument.MeterRegistry.class)
                        .get("executor.actions").tags("result","succeeded","type","post_comment").functionCounter().count()==1);
                for (String name:names) {
                    var detail=http.send(HttpRequest.newBuilder(URI.create(management+"metrics/"+name))
                            .header("Authorization",basic).build(),HttpResponse.BodyHandlers.ofString());
                    assertThat(detail.statusCode()).as(name).isEqualTo(200);
                    assertThat(detail.body()).contains("measurements");
                }
                var health=http.send(HttpRequest.newBuilder(URI.create(management+"health")).build(),HttpResponse.BodyHandlers.ofString());
                assertThat(health.statusCode()).isEqualTo(200);
                System.out.println("Operational health "+health.body());
                assertThat(db.queryForObject("SELECT count(*) FROM operational_state WHERE state='healthy'",Integer.class)).isEqualTo(2);
                verify(reader,times(2)).checkQuota();
            }
        } finally { server.stop(); }
    }
}
