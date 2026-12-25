package com.akshay.triageagent.webhook;

import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.Locale;
import java.util.Map;

import com.akshay.triageagent.config.RepositoryProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("api")
public class WebhookController {
    private static final Logger LOG = LoggerFactory.getLogger(WebhookController.class);
    private final RepositoryProperties repository;
    private final WebhookProperties properties;
    private final EnqueueService service;

    public WebhookController(RepositoryProperties repository, WebhookProperties properties, EnqueueService service) {
        this.repository = repository;
        this.properties = properties;
        this.service = service;
    }

    @PostMapping(HmacSignatureFilter.PATH)
    ResponseEntity<Map<String, String>> receive(@RequestHeader("X-GitHub-Event") String event,
            @RequestHeader("X-GitHub-Delivery") String delivery,
            @RequestAttribute(HmacSignatureFilter.BODY) byte[] body) {
        if ("ping".equals(event)) {
            return reply(200, "pong");
        }
        if (!"issues".equals(event)) {
            return reply(202, "ignored_event");
        }
        try {
            var parsed = IssueEvent.parse(body);
            if (parsed.isEmpty()) {
                return reply(202, "ignored_action");
            }
            IssueEvent issue = parsed.get();
            MDC.put("issueNumber",Integer.toString(issue.number()));
            if (!repository.fullName().equalsIgnoreCase(issue.repository())) {
                return reply(202, "foreign_repo");
            }
            if (properties.botLogins().contains(issue.sender())) {
                return reply(202, "self_generated");
            }
            var result = service.enqueue(delivery, event, issue, body);
            return reply(202, result.name().toLowerCase(Locale.ROOT));
        } catch (IssueEvent.InvalidPayload ignored) {
            return reply(400, "invalid_payload");
        } catch (DataAccessException | TransactionException failure) {
            // The transactional proxy has already completed rollback or reported commit failure.
            return temporary(failure) ? reply(503, "database_unavailable") : reply(500, "persistence_failed");
        }
    }

    private static boolean temporary(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTransientException || cause instanceof TransactionTimedOutException) {
                return true;
            }
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                return state.startsWith("08") || state.startsWith("40") || state.startsWith("53")
                        || state.equals("55P03") || state.equals("57014") || state.equals("57P01")
                        || state.equals("57P02") || state.equals("57P03");
            }
        }
        return failure instanceof TransientDataAccessException;
    }

    private static ResponseEntity<Map<String, String>> reply(int code, String status) {
        var log = code >= 400 || status.equals("foreign_repo") ? LOG.atWarn() : LOG.atInfo();
        log.log("Webhook deliveryId={} status={}", MDC.get("deliveryId"), status);
        return ResponseEntity.status(code).body(Map.of("status", status));
    }
}
