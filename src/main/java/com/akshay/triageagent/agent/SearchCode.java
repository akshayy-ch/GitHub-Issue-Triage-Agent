package com.akshay.triageagent.agent;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import com.akshay.triageagent.snapshot.RepositoryPaths;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

final class SearchCode implements ToolCallback {
    static final String NAME="searchCode";
    static final String DESCRIPTION="Case-sensitive literal search of the pinned repository. Optional directory prefix.";
    static final String SCHEMA="""
        {"type":"object","properties":{"query":{"type":"string"},"pathPrefix":{"type":"string"}},"required":["query"]}
        """;
    record Snippet(String commitSha,String path,int lineStart,int lineEnd,String content) {}

    @Override public ToolDefinition getToolDefinition() {
        return ToolDefinition.builder().name(NAME).description(DESCRIPTION).inputSchema(SCHEMA).build();
    }
    @Override public String call(String args) { throw new ModelOutputException(); }

    String dispatch(RunContext run,ToolCall call,Redactor redact) {
        run.check();
        if (!NAME.equals(call.name()) || !"function".equals(call.type())) throw new ModelOutputException();
        var args=Json.parse(call.arguments(),2048);
        boolean prefix=args.has("pathPrefix");
        if (prefix) Json.exact(args,"query","pathPrefix"); else Json.exact(args,"query");
        String q=Json.string(args.get("query"),256);
        String path=prefix ? Json.string(args.get("pathPrefix"),240) : "";
        if (q.isBlank() || Json.bytes(q)>256 || q.codePoints().anyMatch(Character::isISOControl)
                || !path.isEmpty() && !RepositoryPaths.valid(path)) throw new ModelOutputException();
        long start=System.nanoTime();
        int step=run.reserveTool();
        var returned=new ArrayList<Snippet>();
        String error=null;
        try {
            if (run.snapshot==null || run.snapshot.sha()==null) throw new IOException();
            for (var hit : run.snapshot.search(q,path,run::check)) {
                run.check();
                if (!redact.data(hit.path()).equals(hit.path()) || hit.content().length()>run.availableBytes()) continue;
                returned.add(new Snippet(run.snapshot.sha(),hit.path(),hit.lineStart(),hit.lineEnd(),redact.data(hit.content())));
                if (Json.bytes(Json.encode(returned))>run.availableBytes()) returned.removeLast();
            }
        } catch (IOException unavailable) {
            returned.clear();
            error="CODE_UNAVAILABLE";
        }
        run.check();
        String result=error==null ? Json.encode(returned) : "{\"error\":\"code search unavailable\"}";
        run.addBytes(result);
        run.journal.tool(new RunJournal.Tool(step,NAME,Json.encode(Map.of("query",redact.data(q),"pathPrefix",redact.data(path))),
                result,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),error==null,error));
        run.check();
        run.snippets.addAll(returned);
        return result;
    }
}
