package com.akshay.triageagent.approval;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.approval.ApprovedManifest.Execution;
import com.akshay.triageagent.approval.Confirmations.Binding;
import com.akshay.triageagent.approval.Confirmations.Selection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;

import static org.assertj.core.api.Assertions.*;

class ApprovalTests {
    private final UUID id = UUID.randomUUID();
    private final UUID run = UUID.randomUUID();
    private final String hash = "a".repeat(64);
    private final Selection actions = new Selection(List.of("bug"), "Check");

    @Test void stableIdentityOnly() {
        var reviewers = new Reviewers("42,3000000000");
        for (String login : List.of("old-name", "new-name")) {
            for (Number id : List.of(42, 3000000000L)) {
                var identity = reviewers.authorize(new DefaultOAuth2User(Set.of(),
                        Map.of("id",id,"login",login,"email","private"),"login"));
                assertThat(identity.getAttributes()).containsOnlyKeys("id","login");
                assertThat(identity.getName()).isEqualTo(id.toString());
                assertThat(identity.getAuthorities()).extracting("authority").containsExactly("ROLE_REVIEWER");
            }
        }
        for (Object id : List.of("42",42.0,-42,0,43,true)) {
            assertThatThrownBy(() -> reviewers.authorize(new DefaultOAuth2User(Set.of(),
                    Map.of("id",id,"login","old-name"),"login"))).isInstanceOf(OAuth2AuthenticationException.class);
        }
        assertThatThrownBy(() -> reviewers.authorize(new DefaultOAuth2User(Set.of(),
                Map.of("login","old-name"),"login"))).isInstanceOf(OAuth2AuthenticationException.class);
        assertThatThrownBy(() -> reviewers.authorize(new DefaultOAuth2User(Set.of(),
                Map.of("id",42,"login","bad login"),"id"))).isInstanceOf(OAuth2AuthenticationException.class);
    }

    @ParameterizedTest @ValueSource(strings={"", "0", "42,", "old-name", "1,1", "4.2", "-1"})
    void invalidAllowList(String ids) {
        assertThatIllegalArgumentException().isThrownBy(() -> new Reviewers(ids));
    }

    @Test void singleUseBoundedAndExpiring() {
        var clock = new AtomicLong();
        var tickets = new Confirmations(clock::get);
        var b = new Binding(id,1,42,"a/b",1,7,hash,actions);
        var valid = tickets.issue(b);
        assertThat(tickets.consume(valid,b)).isTrue();
        assertThat(tickets.consume(valid,b)).isFalse();
        for (var other : List.of(new Binding(id,2,42,"a/b",1,7,hash,actions),
                new Binding(id,1,43,"a/b",1,7,hash,actions),
                new Binding(run,1,42,"a/b",1,7,hash,actions),
                new Binding(id,1,42,"a/b",1,8,hash,actions),
                new Binding(id,1,42,"a/b",1,7,"b".repeat(64),actions),
                new Binding(id,1,42,"a/b",1,7,hash,new Selection(List.of(),"Check")),
                new Binding(id,1,42,"a/b",1,7,hash,new Selection(List.of("bug"),"Changed")))) {
            var ticket = tickets.issue(b);
            assertThat(tickets.consume(ticket,other)).isFalse();
            assertThat(tickets.consume(ticket,b)).isFalse();
        }
        var expired = tickets.issue(b);
        clock.set(Duration.ofMinutes(5).toNanos());
        assertThat(tickets.consume(expired,b)).isFalse();
        var evicted = tickets.issue(b);
        for (int i = 0; i < 1024; i++) tickets.issue(b);
        assertThat(tickets.consume(evicted,b)).isFalse();
    }

    @Test void manifestAndPayloadIntegrity() {
        var labels = List.of("z", "bug");
        var m = new ApprovedManifest(id,run,2,"a/b",1,hash,labels,"Check");
        var rows = m.executions();
        assertThat(m.hash()).matches("[0-9a-f]{64}").isEqualTo(new ApprovedManifest(id,run,2,"a/b",1,hash,
                List.of("bug","z"),"Check").hash());
        assertThat(rows).extracting(Execution::type).containsExactly("APPLY_LABELS","POST_COMMENT");
        assertThat(rows.getLast().payload()).contains("<!-- triage-run:" + run + ":" + id + " -->");
        m.verify(m.hash(),rows.reversed());
        for (var modified : List.of(new ApprovedManifest(id,run,2,"a/c",1,hash,labels,"Check"),
                new ApprovedManifest(id,run,3,"a/b",1,hash,labels,"Check"),
                new ApprovedManifest(id,run,2,"a/b",2,hash,labels,"Check"),
                new ApprovedManifest(id,run,2,"a/b",1,hash,List.of("bug"),"Check"),
                new ApprovedManifest(id,run,2,"a/b",1,hash,labels,"Other"),
                new ApprovedManifest(id,run,2,"a/b",1,"b".repeat(64),labels,"Check"))) {
            assertThat(modified.hash()).isNotEqualTo(m.hash());
        }
        assertThatThrownBy(() -> m.verify(null,rows)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> m.verify(m.hash(),rows.subList(0,1))).isInstanceOf(IllegalStateException.class);
        for (var row : rows) {
            assertThat(row.key()).isEqualTo(id + ":" + row.type());
            assertThat(Json.parse(row.payload(),65536).path("approvedContentHash").asString()).isEqualTo(hash);
            for (var key : List.of("manifestVersion","contentHashVersion","approvedContentHash","labels",
                    "actionType","marker","comment")) {
                var changed = new ArrayList<>(rows);
                changed.set(rows.indexOf(row),new Execution(row.type(),row.key(),
                        row.payload().replace("\"" + key + "\"","\"unknown\"")));
                assertThatThrownBy(() -> m.verify(m.hash(),changed)).isInstanceOf(IllegalStateException.class);
            }
            var changed = new ArrayList<>(rows);
            changed.set(rows.indexOf(row),new Execution(row.type(),row.key(),row.payload().replace(".v1",".v9")));
            assertThatThrownBy(() -> m.verify(m.hash(),changed)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(new ApprovedManifest(id,run,2,"a/b",1,hash,labels,"").executions()).extracting(Execution::type)
                .containsExactly("APPLY_LABELS");
        assertThat(new ApprovedManifest(id,run,2,"a/b",1,hash,List.of(),"Check").executions()).extracting(Execution::type)
                .containsExactly("POST_COMMENT");
        assertThatIllegalArgumentException().isThrownBy(() -> new ApprovedManifest(id,run,2,"a/b",1,hash,List.of(),""));
    }
}
