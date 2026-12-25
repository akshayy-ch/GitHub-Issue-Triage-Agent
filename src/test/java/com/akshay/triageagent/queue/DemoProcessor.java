package com.akshay.triageagent.queue;

import com.akshay.triageagent.github.GithubReader;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.akshay.triageagent.agent.AgentFixtures.*;

public final class DemoProcessor {
    public static TriageProcessor create(ApplicationContext context,GithubReader mock) {
        return new GeminiProcessor(context.getBean(JobQueue.class),context.getBean(JdbcTemplate.class),mock,
                loop(prompt -> response(new AssistantMessage(RESULT),12),mock),
                LIMITS,PRICE,REDACT,List.of(),null,List.of());
    }
}
