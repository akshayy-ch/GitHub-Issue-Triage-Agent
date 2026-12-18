package com.akshay.triageagent.agent;

import java.io.IOException;
import com.akshay.triageagent.snapshot.CodeIndex;
import java.util.*;
import java.util.concurrent.TimeUnit;
import com.akshay.triageagent.snapshot.RepositoryPaths;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

final class SearchCode implements ToolCallback {
    static final String NAME="searchCode";
    static final String DESCRIPTION="Case-sensitive literal search of the pinned repository. Nonblank query up to 256 UTF-8 bytes, no controls. Omit pathPrefix or use empty string for root, otherwise use a relative directory without trailing slash. No extra keys.";
    static final String SCHEMA="""
        {"type":"object","properties":{"query":{"type":"string"},"pathPrefix":{"type":"string"}},"required":["query"]}
        """;
    record Snippet(String commitSha,String path,int lineStart,int lineEnd,String content) {}

    @Override public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder().name(NAME).description(DESCRIPTION).inputSchema(SCHEMA).build();
    }
    @Override public String call(String args) { throw new ModelOutputException(); }

    String dispatch(RunContext run,ToolCall call,Redactor redact) {
        return prepare(run,call,redact).get();
    }

    java.util.function.Supplier<String> prepare(RunContext run,ToolCall call,Redactor redact) {
        run.check();
        if (!NAME.equals(call.name()) || !"function".equals(call.type())) throw new ModelOutputException();
        var args=Json.parse(call.arguments(),2048);
        boolean prefix=args.has("pathPrefix");
        if (prefix) Json.exact(args,"query","pathPrefix"); else Json.exact(args,"query");
        String q=Json.string(args.get("query"),256);
        String path=prefix ? Json.string(args.get("pathPrefix"),240) : "";
        if (q.isBlank() || Json.bytes(q)>256 || q.codePoints().anyMatch(Character::isISOControl)
                || !path.isEmpty() && !RepositoryPaths.valid(path)) throw new ModelOutputException();
        return () -> execute(run,redact,q,path);
    }

    private record Outcome(String json, List<Snippet> snippets, String error) {}

    private String execute(RunContext run,Redactor redact,String q,String path) {
        long start=run.nanoTime();
        var guard=new CodeIndex.Guard(run::check,run::nanoTime);
        int step=run.reserveTool();
        var returned=new ArrayList<Snippet>();
        String arguments=Json.encode(Map.of("query",redact.data(q),"pathPrefix",redact.data(path)));
        Outcome settled;
        try {
            if (run.snapshot==null || run.snapshot.sha()==null) throw new IOException();
            for (var hit : run.snapshot.search(q,path,guard)) {
                guard.run();
                if (!redact.data(hit.path()).equals(hit.path()) || hit.content().length()>run.availableBytes()) continue;
                String content=redact.data(hit.content());
                int lines=hit.lineEnd()-hit.lineStart()+1;
                if (hit.lineStart()<1 || lines>40 || content.split("\n",-1).length!=lines) continue;
                returned.add(new Snippet(run.snapshot.sha(),hit.path(),hit.lineStart(),hit.lineEnd(),content));
                if (Json.bytes(Json.encode(returned))>run.availableBytes()) returned.removeLast();
            }
            var success=new Outcome(Json.encode(returned),List.copyOf(returned),null);
            guard.run();
            settled=success;
        } catch (IOException | CodeIndex.Expired failure) {
            run.check();
            settled=new Outcome("{\"error\":\"code search unavailable\"}",List.of(),
                    failure instanceof CodeIndex.Expired ? "CODE_TIMEOUT" : "CODE_UNAVAILABLE");
        }
        run.addBytes(settled.json());
        run.journal.tool(new RunJournal.Tool(step,NAME,arguments,settled.json(),
                TimeUnit.NANOSECONDS.toMillis(run.nanoTime()-start),settled.error()==null,settled.error()));
        // Persistence records the settled outcome. Delivery still requires live authority.
        run.check();
        run.snippets.addAll(settled.snippets());
        return settled.json();
    }
}
