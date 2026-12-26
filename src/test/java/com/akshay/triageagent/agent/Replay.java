package com.akshay.triageagent.agent;

import java.nio.file.*;
import java.util.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import static com.akshay.triageagent.agent.Benchmark.*;

final class Replay implements ChatModel {
    static final Path PATH = ROOT.resolve("replay-v1.json");
    record Reply(String text, String tool, String arguments) {
        AssistantMessage message() {
            return tool == null ? new AssistantMessage(text) : AgentFixtures.request(tool,arguments);
        }
    }
    private final Map<String,Reply> tape;
    private final Prompts prompts;

    Replay(Prompts prompts, Map<String,Reply> tape) {
        this.prompts = prompts;
        this.tape = tape;
    }

    static Map<String,Reply> load() throws Exception {
        return JSON.readValue(Files.readString(PATH),new tools.jackson.core.type.TypeReference<>() {});
    }

    static String key(Prompts p, List<Message> messages) {
        // Compare the exact generated user message before using its boundary-independent identity.
        if (messages.size()<2 || !(messages.getFirst() instanceof SystemMessage)
                || !(messages.get(1) instanceof UserMessage) || !p.user().equals(messages.get(1).getText()))
            throw new IllegalStateException("Unexpected evaluation prompt");
        var fields = new ArrayList<>(List.of("eval.turn.v1",p.replayHash(),messages.getFirst().getText()));
        for (var m : messages.subList(2,messages.size())) {
            fields.add(m.getMessageType().name());
            fields.add(switch (m) {
                case AssistantMessage a -> Json.encode(List.of(a.getText(),a.getToolCalls()));
                case ToolResponseMessage t -> Json.encode(t.getResponses());
                default -> m.getText();
            });
        }
        return SnapshotHash.digest(fields.toArray(String[]::new));
    }

    @Override public ChatResponse call(Prompt request) {
        var k = key(prompts,request.getInstructions());
        var reply = tape.get(k);
        if (reply == null) throw new IllegalStateException("No recording for "+k);
        return AgentFixtures.response(reply.message(),100);
    }
}
