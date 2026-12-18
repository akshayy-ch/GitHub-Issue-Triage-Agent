package com.akshay.triageagent.agent;

import java.io.IOException;
import java.net.ProtocolException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import okhttp3.Request;
import okhttp3.RequestBody;
import okio.Buffer;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Per-exchange provenance. Never retain the provider document or log parts. */
final class GeminiWire {
    private static final Set<String> PART_KEYS=Set.of("functionCall","text","thought","thoughtSignature");
    private static final Set<String> CALL_KEYS=Set.of("id","name","args");
    private boolean omitted;
    private boolean invalidId;
    private String nativeId;
    private int calls;
    List<ToolResponse> expected=List.of();
    boolean correlationFailure;
    private boolean unsupported;
    int bytes;

    // Text is nested in the SDK's JSON document, including the JSON inside the user message.
    // Keep the existing 1024 bytes for contents/parts, roles and generationConfig only.
    static long promptBytes(String system, String user) {
        return 1024L + Json.bytes(Json.encode(system)) + Json.bytes(Json.encode(user));
    }

    static int declarationBytes(List<ToolCallback> tools) {
        if (tools.isEmpty()) return 0;
        var declarations=tools.stream().map(ToolCallback::getToolDefinition)
                .map(tool->Map.of("name",tool.name(),"description",tool.description(),
                        "parameters",Json.parse(tool.inputSchema(),RunContext.ARGUMENT)))
                .toList();
        // Pinned adapter groups definitions together. The enclosing braces cover the joining comma.
        return Json.bytes(Json.encode(Map.of("tools",List.of(Map.of("functionDeclarations",declarations)))));
    }

    void inspect(String json, int limit) {
        try {
            var candidates=Json.parse(json,limit).path("candidates");
            if (!candidates.isArray() || candidates.size()!=1) {
                unsupported=true;
                return;
            }
            var content=candidates.get(0).path("content");
            var parts=content.path("parts");
            if (!parts.isArray()) {
                unsupported=true;
                return;
            }
            bytes=Json.bytes(Json.encode(content));

            for (var part : parts) {
                if (part.has("functionCall")) {
                    calls++;
                    var call=part.get("functionCall");
                    if (!call.isObject() || !CALL_KEYS.containsAll(call.propertyNames())
                            || part.has("text") || part.path("thought").asBoolean(false)) unsupported=true;
                    omitted=!call.has("id");
                    invalidId=!omitted && !call.get("id").isString();
                    if (!invalidId && !omitted) nativeId=call.get("id").asString();
                }
                if (!part.isObject() || !PART_KEYS.containsAll(part.propertyNames()))
                    unsupported=true;
            }
            // Spring adds an empty text field on replay of a signature-only part.
            bytes+=Json.bytes("\"text\":\"\",")*parts.size();
            omitted=omitted && calls==1 && !unsupported;
        } catch (ModelOutputException malformed) {
            unsupported=true;
        }
    }

    boolean matchesCalls(int count) {
        return !unsupported && calls==count;
    }

    boolean validId(String id) {
        if (omitted) return id==null || id.isEmpty();
        if (invalidId || calls>0 && !java.util.Objects.equals(id,nativeId)) return false;
        return id==null || id.length()<=256 && !id.isBlank()
                && id.codePoints().noneMatch(Character::isISOControl)
                && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(id);
    }

    // Spring AI 2.1 emits the name but omits FunctionResponse.id. Only pair adjacent
    // model and user turns. Never derive an identifier from a tool result.
    Request correlate(Request request, int limit) throws IOException {
        if (expected.isEmpty()) return request;
        var body=request.body();
        correlationFailure=true;
        if (body==null || body.contentLength()<1 || body.contentLength()>limit) {
            // The existing network size gate owns budget classification.
            correlationFailure=false;
            return request;
        }
        var links=expected.iterator();
        var buffer=new Buffer();
        body.writeTo(buffer);
        var root=Json.parse(buffer.readUtf8(),limit);
        JsonNode pending=null;
        boolean changed=false;
        for (var content : root.path("contents")) {
            if (pending!=null && (!"user".equals(content.path("role").asString())
                    || !content.path("parts").path(0).has("functionResponse"))) throw new ProtocolException();
            for (var part : content.path("parts")) {
                if (part.has("functionCall")) {
                    if (pending!=null || !"model".equals(content.path("role").asString())) throw new ProtocolException();
                    pending=part.get("functionCall");
                }
                if (part.has("functionResponse")) {
                    if (pending==null || !"user".equals(content.path("role").asString())
                            || !(part.get("functionResponse") instanceof ObjectNode response)
                            || !pending.path("name").equals(response.path("name"))) throw new ProtocolException();
                    if (!links.hasNext()) throw new ProtocolException();
                    var link=links.next();
                    boolean absent=link.id()==null || link.id().isEmpty();
                    boolean sameId=absent ? !pending.has("id") : link.id().equals(pending.path("id").asString());
                    if (!sameId || !link.name().equals(pending.path("name").asString())) throw new ProtocolException();
                    if (response.has("id") && !response.get("id").equals(pending.get("id"))) throw new ProtocolException();
                    if (pending.has("id") && !response.has("id")) {
                        response.put("id",pending.get("id").asString());
                        changed=true;
                    }
                    pending=null;
                }
            }
        }
        if (pending!=null || links.hasNext()) throw new ProtocolException();
        correlationFailure=false;
        return changed ? request.newBuilder().post(RequestBody.create(Json.encode(root),body.contentType())).build() : request;
    }
}
