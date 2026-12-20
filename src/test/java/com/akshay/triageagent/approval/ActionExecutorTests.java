package com.akshay.triageagent.approval;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.akshay.triageagent.agent.AgentFixtures;
import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.approval.ActionStore.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.*;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.queue.RetryableException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import static org.mockito.Mockito.*;

class ActionExecutorTests {
    private final ActionStore store = mock(ActionStore.class);
    private final GithubWriter writer = mock(GithubWriter.class);
    private final Target target = new Target(UUID.randomUUID(),1,UUID.randomUUID());
    private final Lease lease = new Lease(target,1,"test",1,4,null);
    private final Label bug = new Label(2,"bug","","");
    private final String url = "https://github.com/fixture/test/issues/1";
    private final ApprovedManifest manifest = new ApprovedManifest(target.parent(),UUID.randomUUID(),2,
            "fixture/test",1,SnapshotHash.content(AgentFixtures.open()),List.of("bug"),"Check");
    private final String body = "Check\n\n"+manifest.marker();
    private final Comment posted = new Comment(9,body,new Author(20,"executor","User"),Instant.EPOCH);
    private final ActionExecutor executor = new ActionExecutor(store,writer,AgentFixtures.LIMITS,
            new QueueProperties(4,Duration.ofMinutes(5),Duration.ofSeconds(30)),
            new CredentialProperties(null,null,"fixture-write",null,null,null),
            new RepositoryProperties("fixture","test"),new MockEnvironment()
                    .withProperty("triage.agent.exclusive-label-groups[0]","bug,feature"),20);

    private Issue issue(String title,String text,String state,Label... labels) {
        return new Issue(10,1,title,text,state,Instant.EPOCH,AgentFixtures.open().author(),"NONE",List.of(labels),url);
    }

    @BeforeEach void setup() {
        when(writer.issue(1)).thenReturn(issue("A title","body","open"));
        when(writer.accountId()).thenReturn(20L);
        when(writer.repositoryLabels()).thenReturn(List.of(bug));
        when(writer.addLabels(1,List.of("bug"))).thenReturn(List.of(bug));
        when(writer.postComment(1,body)).thenReturn(posted);
        when(store.load(lease)).thenReturn(work("POST_COMMENT"));
    }

    private Work work(String type) { return new Work(manifest,10,type,null,"[]",false); }
    private void run() { executor.execute(lease,new AtomicBoolean()); }
    private void noWrite() {
        verify(writer,never()).addLabels(anyInt(),anyList());
        verify(writer,never()).postComment(anyInt(),anyString());
    }

    @Test void shutdownDrainsClaimAndStopsPolling() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var once = new AtomicBoolean();
        when(store.claim(anyString())).thenAnswer(call -> once.compareAndSet(false,true) ? lease : null);
        when(writer.postComment(1,body)).thenAnswer(call -> {
            entered.countDown();
            release.await(5,java.util.concurrent.TimeUnit.SECONDS);
            return posted;
        });
        executor.start();
        try {
            org.assertj.core.api.Assertions.assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var stop = Thread.startVirtualThread(executor::close);
            release.countDown();
            stop.join();
            verify(store).finish(lease,null,null,url+"#issuecomment-9",null);
            verify(writer,times(1)).postComment(1,body);
        } finally { release.countDown(); }
    }

    @Test void staleParentAllowsOnlyReadOnlyReconciliation() {
        var retry = new Lease(target,2,"retry",2,4,"EXPIRED");
        when(store.load(retry)).thenReturn(new Work(manifest,10,"POST_COMMENT",null,null,true));
        when(writer.listComments(1)).thenReturn(List.of(posted));
        executor.execute(retry,new AtomicBoolean());
        noWrite();
        verify(store).finish(retry,null,null,url+"#issuecomment-9",null);
    }

    @ParameterizedTest @ValueSource(strings={"title","body","closed","exclusive"})
    void changeDuringEnumeration(String change) {
        when(store.load(lease)).thenReturn(work("APPLY_LABELS"));
        when(writer.repositoryLabels()).thenAnswer(call -> {
            var changed = switch (change) {
                case "title" -> issue("New title","body","open");
                case "body" -> issue("A title","changed","open");
                case "closed" -> issue("A title","body","closed");
                default -> issue("A title","body","open",new Label(3,"feature","",""));
            };
            when(writer.issue(1)).thenReturn(changed);
            return List.of(bug);
        });
        run();
        noWrite();
        verify(store).finish(lease,change.equals("exclusive")?"CONFLICT":"STALE",null,null,null);
    }

    @ParameterizedTest @ValueSource(strings={"CONTENT_DIVERGED","DUPLICATE_EFFECT","DUPLICATE_DIVERGED"})
    void existingEffectWarnings(String warning) {
        var edited = new Comment(9,"Updated\n\n"+manifest.marker(),posted.author(),Instant.EPOCH);
        var second = new Comment(10,body,posted.author(),Instant.EPOCH);
        when(writer.listComments(1)).thenReturn(switch (warning) {
            case "CONTENT_DIVERGED" -> List.of(edited);
            case "DUPLICATE_EFFECT" -> List.of(posted,second);
            default -> List.of(edited,second);
        });
        run();
        noWrite();
        verify(store).finish(lease,null,warning,url+"#issuecomment-9",null);
    }

    @ParameterizedTest @ValueSource(strings={"repeat","edited","removedMarker","otherAuthor","nullAuthor"})
    void overlappingCommentRecords(String scenario) {
        var copy = switch (scenario) {
            case "edited" -> new Comment(9,"Edited "+manifest.marker(),posted.author(),Instant.EPOCH);
            case "removedMarker" -> new Comment(9,"Edited",posted.author(),Instant.EPOCH);
            case "otherAuthor" -> new Comment(9,body,new Author(99,"other","User"),Instant.EPOCH);
            case "nullAuthor" -> new Comment(9,"Edited",null,Instant.EPOCH);
            default -> posted;
        };
        when(writer.listComments(1)).thenReturn(List.of(copy,posted));
        run();
        noWrite();
        if (scenario.endsWith("Author")) verify(store).finish(lease,"MALFORMED",null,null,null);
        else verify(store).finish(lease,null,scenario.equals("repeat")?null:"CONTENT_DIVERGED",url+"#issuecomment-9",null);
    }

    @AfterEach void close() { executor.close(); }

    @ParameterizedTest @ValueSource(strings={"add","present","removed","exclusive"})
    void additive(String scenario) {
        when(store.load(lease)).thenReturn(work("APPLY_LABELS"));
        if (scenario.equals("present")) when(writer.issue(1)).thenReturn(issue("A title","body","open",bug));
        if (scenario.equals("removed")) when(writer.repositoryLabels()).thenReturn(List.of());
        if (scenario.equals("exclusive")) when(writer.issue(1)).thenReturn(issue("A title","body","open",
                new Label(3,"feature","","")));
        run();
        if ("add".equals(scenario)) verify(writer).addLabels(1,List.of("bug"));
        else noWrite();
        if ("exclusive".equals(scenario)) verify(store).finish(lease,"CONFLICT",null,null,null);
        else verify(store).finish(lease,null,scenario.equals("add")?"ADDED_DROPPED_0":
                scenario.equals("removed")?"NO_OP_DROPPED_1":"NO_OP_DROPPED_0",null,null);
    }

    @ParameterizedTest @ValueSource(strings={"title","body","closed","sibling"})
    void stale(String reason) {
        when(writer.issue(1)).thenReturn(issue(reason.equals("title")?"Other title":"A title",
                reason.equals("body")?"changed":"body",reason.equals("closed")?"closed":"open"));
        if (reason.equals("sibling")) when(store.load(lease)).thenReturn(work("POST_COMMENT"),
                new Work(manifest,10,"POST_COMMENT",null,"[]",true));
        run();
        noWrite();
        verify(store).finish(lease,"STALE",null,null,null);
    }

    @ParameterizedTest @ValueSource(strings={"new","other","own","timeout","crash"})
    void reconcile(String scenario) {
        if (scenario.equals("other")) when(writer.listComments(1)).thenReturn(List.of(
                new Comment(3,body,new Author(30,"executor","User"),Instant.EPOCH)));
        if (scenario.equals("own") || scenario.equals("crash")) when(writer.listComments(1)).thenReturn(List.of(posted));
        if (scenario.equals("timeout")) {
            when(writer.postComment(1,body)).thenThrow(new RetryableException());
            when(writer.listComments(1)).thenReturn(List.of()).thenReturn(List.of(posted));
        }
        Lease current = scenario.equals("crash") ? new Lease(target,2,"test",2,4,"EXPIRED") : lease;
        when(store.load(current)).thenReturn(work("POST_COMMENT"));
        executor.execute(current,new AtomicBoolean());
        if (scenario.equals("own") || scenario.equals("crash")) noWrite();
        else verify(writer).postComment(1,body);
        verify(store).finish(current,null,null,url+"#issuecomment-9",null);
    }

    @ParameterizedTest @ValueSource(strings={"account","pagination","lease","integrity","sanitize","unknownAuthor","wrongIssue"})
    void failClosed(String reason) {
        switch (reason) {
            case "unknownAuthor" -> when(writer.listComments(1)).thenReturn(List.of(new Comment(4,body,null,Instant.EPOCH)));
            case "wrongIssue" -> when(store.load(lease)).thenReturn(new Work(manifest,11,"POST_COMMENT",null,null,false));
            case "account" -> when(writer.accountId()).thenReturn(12L);
            case "pagination" -> when(writer.listComments(1)).thenThrow(new MalformedResponse());
            case "lease" -> when(store.load(lease)).thenReturn(work("POST_COMMENT")).thenThrow(new Lost());
            case "integrity" -> when(store.load(lease)).thenThrow(new Integrity());
            case "sanitize" -> when(store.load(lease)).thenReturn(new Work(new ApprovedManifest(target.parent(),
                    manifest.runId(),2,"fixture/test",1,manifest.approvedContentHash(),List.of(),"@other"),
                    10,"POST_COMMENT",null,null,false));
        }
        run();
        noWrite();
        if (reason.equals("lease")) verify(store,never()).finish(any(),any(),any(),any(),any());
    }
}
