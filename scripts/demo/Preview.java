package com.akshay.triageagent.approval;

import java.time.Instant;
import java.util.*;

import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.approval.ReviewStore.Proposal;
import com.akshay.triageagent.config.RuntimeRoleIsolationTests;
import com.akshay.triageagent.github.GithubReader;
import com.akshay.triageagent.github.GithubResponses.*;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// Generates GET-only snapshots using the isolated MVC test application.
public class Preview {
    private final ActionStore actions = mock(ActionStore.class);
    private final ReviewStore store = mock(ReviewStore.class);
    private final GithubReader reader = mock(GithubReader.class);
    private final UUID id = new UUID(0,1);
    private final String repo = "sample-org/sandbox";
    private ConfigurableApplicationContext context;
    private MockMvc mvc;
    void start() throws Exception {
        when(reader.repository()).thenReturn(repo);
        var app = RuntimeRoleIsolationTests.application(Map.of("TRIAGE_RUNTIME_ROLE", "api"));
        app.addInitializers(c -> {
            var ctx = (GenericApplicationContext) c;
            ctx.registerBean("testActions", ActionStore.class, () -> actions, b -> b.setPrimary(true));
            ctx.registerBean("testReader", GithubReader.class, () -> reader, b -> b.setPrimary(true));
            ctx.registerBean("testStore", ReviewStore.class, () -> store, b -> b.setPrimary(true));
        });
        int port;
        try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        context = app.run("--management.server.port=" + port, "--triage.agent.exclusive-label-groups[0]=bug,feature");
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
    }

    void close() { if (context != null) context.close(); }

    private RequestPostProcessor user(long id) {
        var client = context.getBean(ClientRegistrationRepository.class).findByRegistrationId("github");
        return oauth2Login().clientRegistration(client).attributes(a -> {
            a.put("id", id);
            a.put("login", "reviewer");
        }).authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_REVIEWER"));
    }

    public static void main(String[] args) throws Exception {
        var preview = new Preview();
        try {preview.start(); preview.preview();} finally {preview.close();}
    }
    void preview() throws Exception {
        String[] titles={"Cache invalidation fails after a workspace rename","Support custom retry intervals for webhooks","Clarify configuration for self-hosted runners","Pagination skips the first item on page two","Link to the latest release from the changelog","Export times out for large workspaces","Retire a duplicate support request"};
        String[] states={"PENDING_APPROVAL","PENDING_APPROVAL","EXECUTED","PENDING_APPROVAL","APPROVED","EXECUTION_FAILED","REJECTED"};
        String body="After renaming a workspace, the sidebar still shows its previous name. A hard refresh fixes the issue.\n\nSteps to reproduce\n1. Open Settings and rename a workspace.\n2. Return to the project list.\n3. Compare the sidebar with the project header.";
        var rows=new ArrayList<Map<String,Object>>();
        var events=new ArrayList<Map<String,Object>>();
        String[] kinds={"Proposal","Proposal","POST_COMMENT","Review","Proposal"};
        String[] results={"Created","Created","SUCCEEDED","Approved","Created"};
        int[] activity={0,1,2,2,3};
        when(reader.freshLabels()).thenReturn(List.of(new Label(1,"bug","",""),new Label(2,"frontend","",""),new Label(3,"documentation","",""),new Label(4,"enhancement","",""),new Label(5,"help wanted","","")));
        for(int i=0;i<titles.length;i++){
            UUID key=new UUID(0,i+1);
            var issue=new Issue(7,i+1,titles[i],i==0?body:"Please review the behavior described in the title.","open", Instant.EPOCH,new Author(1,"user","User"),"NONE",List.of(),"https://github.com/"+repo+"/issues/"+(i+1));
            when(reader.getIssue(i+1)).thenReturn(issue);
            var f=new HashMap<String,Object>();
            for (String field : List.of("duplicate_issue_number","confidence","needs_human_triage","validation_notes")) f.put(field,null);
            f.put("issue_title",titles[i]);f.put("issue_body",issue.body());
            f.put("model_name","Synthetic fixture");f.put("latency_ms","1280");f.put("estimated_cost_usd","0.002");
            f.put("triage_summary",i==0?"The sidebar appears to reuse a cached workspace name after a successful rename.":"Review the issue with a maintainer.");
            f.put("rationale",i==0?"The header updates immediately, while the sidebar only changes after a refresh. A similar issue affected the project list.":"The request needs more context.");
            when(store.read(repo,key,false)).thenReturn(new Proposal(key,UUID.randomUUID(),repo,i+1,"7",1,states[i],i==3?"old":SnapshotHash.review(issue),"0123456789abcdef0123456789abcdef01234567",
            i==0?"""
            [{"type":"ISSUE","ref":"27"},{"type":"CODE","commitSha":"0123456789abcdef0123456789abcdef01234567","ref":"src/workspaces/sidebar.ts","lineStart":31,"lineEnd":45}]
            """:"[]",List.of("bug","frontend"),i==0?"Thanks for the clear reproduction steps. This looks like a stale workspace name in the sidebar cache. Could you share your browser version and confirm whether the previous name also appears in a new tab?":"Thanks for reporting this.",f));
            rows.add(new HashMap<>(Map.of("id",key,"issue_number",i+1,"issue_title",titles[i],"needs_human_triage",i==1,"approval_status",states[i],"created_at","Dec 21, 2026 · 1"+(8-i)+":15")));
            if(i<5)events.add(new HashMap<>(Map.of("id",new UUID(0,activity[i]+1),"issue_number",activity[i]+1,"issue_title",titles[activity[i]],"happened",(i>2?"Dec 20, 2026 · 1":"Dec 21, 2026 · 1")+(8-i)+":15","kind",kinds[i],"state",results[i])));
        }
        when(store.counts(repo)).thenReturn(Map.of("pending",3,"total",7,"executed",1,"failed",1));
        when(store.page(repo,0)).thenReturn(rows.stream().filter(row->row.get("approval_status").equals("PENDING_APPROVAL")).toList());
        when(store.proposals(repo,0,"ALL","",6)).thenReturn(rows.stream().limit(6).toList());
        when(store.proposals(eq(repo),eq(0),anyString(),anyString(),eq(21))).thenAnswer(call->rows.stream().filter(row->(call.getArgument(2).equals("ALL")||call.getArgument(2).equals(row.get("approval_status")))&&row.get("issue_title").toString().toLowerCase().contains(call.<String>getArgument(3))).toList());
        when(store.activity(eq(repo),eq(0),anyInt())).thenReturn(events);
        var pages=new ArrayList<>(List.of("/approvals","/approvals/overview","/approvals/activity","/approvals/getting-started","/approvals/evaluations","/approvals?status=ALL","/approvals?status=EXECUTED","/approvals?status=EXECUTION_FAILED"));
        for(var row:rows){pages.add("/approvals/"+row.get("id"));pages.add("/approvals/"+row.get("id")+"/executions");}
        when(store.executions(new UUID(0,6))).thenReturn(List.of(Map.of("id",id,"action_type","POST_COMMENT","status","DEAD_LETTER","attempt_count",4,"updated_at","Dec 21, 2026","last_error","POSSIBLE","lease_version",7L,"error_class","OUTCOME_UNKNOWN")));
        for(String state:List.of("PENDING_APPROVAL","ALL","EXECUTED","EXECUTION_FAILED","APPROVED","REJECTED","STALE","SUPERSEDED"))
            for(String search:List.of("","cache","missing")) pages.add("/approvals?status="+state+(search.isEmpty()?"":"&q="+search));
        for(String path:pages){
            var result=mvc.perform(get(path).with(user(42))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.writeString(java.nio.file.Path.of("build/interview-preview/pages/"+path.substring(1).replaceAll("[/?=&]","_")+".html"),result.replaceAll("name=\"_csrf\" value=\"[^\"]+\"","name=\"_csrf\" value=\"preview\""));
        }
    }
}
