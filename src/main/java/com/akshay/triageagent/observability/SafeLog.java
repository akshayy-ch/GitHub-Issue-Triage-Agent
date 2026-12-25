package com.akshay.triageagent.observability;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.boot.logging.structured.StructuredLogFormatter;
import tools.jackson.databind.json.JsonMapper;

/** Never serialize a logging event, throwable, arbitrary argument, or caller-supplied context map. */
public class SafeLog implements StructuredLogFormatter<ILoggingEvent> {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ROOT = "com.akshay.triageagent.";
    private static final String STORE = ROOT + "approval.ActionStore";
    private static final String UUID_PATTERN = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final Pattern OUTCOME = Pattern.compile("event=outcome execution=" + UUID_PATTERN
            + " status=(DEAD_LETTER|RETRY_WAIT|SUCCEEDED) reason=(null|STALE|FATAL|INTEGRITY|"
            + "OUTCOME_UNKNOWN|RATE_LIMITED|MALFORMED|RETRYABLE|CONFLICT|ISSUE_UNAVAILABLE) retry=(true|false) refunded=(true|false)");
    private static final Pattern SIGNAL = Pattern.compile("alert=(jobs|executions|age|budget|review|credential|model|database) "
            + "state=(opening|recovery|reminder|unavailable|restored)");
    private static final Pattern START = Pattern.compile("(Checking authenticated PostgreSQL readiness for |"
            + "Authenticated PostgreSQL readiness verified for |Required schema readiness verified for |"
            + "Waiting for required database schema for |Startup complete for )(API|WORKER|EXECUTOR)");

    public static String delivery(String raw) {
        if (raw == null) return null;
        if (raw.matches(UUID_PATTERN) || raw.matches("d-[0-9a-f]{32}")) return raw;
        return "d-" + UUID.nameUUIDFromBytes(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    private static String diagnostic(Object detail) {
        return detail instanceof String s && s.matches("\\[phase=(CONNECT|SCHEMA|UNKNOWN), sqlState=[A-Z0-9]{5}, "
                + "exception=[a-zA-Z0-9.$_]{1,100}, nestedClass=[a-zA-Z0-9.$_]{1,100}, retryable=true\\]") ? s : "";
    }

    private static String event(ILoggingEvent e) {
        if (!e.getLoggerName().startsWith(ROOT)) return "framework";
        String msg = e.getMessage();
        if (msg == null) return "redacted";
        if (e.getLoggerName().equals(STORE) && msg.startsWith("event=outcome ")) {
            String line = e.getFormattedMessage();
            return OUTCOME.matcher(line).matches() ? line : "event=outcome invalid";
        }
        if (e.getLoggerName().endsWith(".AlertEvaluator") && SIGNAL.matcher(e.getFormattedMessage()).matches())
            return e.getFormattedMessage();
        if (e.getLoggerName().endsWith(".StartupReadiness") || e.getLoggerName().endsWith(".DatabaseStartupInitializer")) {
            if (START.matcher(e.getFormattedMessage()).matches()) return e.getFormattedMessage();
            if (msg.startsWith("PostgreSQL is temporarily unavailable"))
                return "PostgreSQL is temporarily unavailable for "
                        + (e.getArgumentArray()[0] instanceof Enum<?> role ? role.name() : "unknown")
                        + "; retrying within the startup deadline " + diagnostic(e.getArgumentArray()[1]);
        }
        return switch (msg) {
            case "Webhook deliveryId={} status={}" -> "webhook";
            case "Queue operation failed, retrying on a later cycle" -> "poll_failed";
            case "Starting queue worker owner={} pid={}" -> "worker_started";
            case "Webhook signature rejected" -> "signature_rejected";
            case "Claimed job={} lease={} owner={}" -> "job_claim";
            case "Finalized job={} run={} success={}" -> "job_finalized";
            case "Issue skipped" -> "skipped";
            case "Discarded result for lost lease job={}", "event=lease_lost execution={}" -> "lease_lost";
            case "Lease renewal failed job={}" -> "renewal_failed";
            case "Uncertain finalization job={}, leaving to recovery" -> "uncertain";
            case "event=executor_interrupted category={}" -> "executor_interrupted";
            case "event=reconciliation outcome=unavailable execution={}" -> "reconciliation_unavailable";
            case "event=reconciliation proposal={} matches={}" -> "reconciliation";
            case "enqueued","run_started","staged","approved","saved","rejected","claim","recovery","rollup",
                 "manual_schedule","expired","retention_failed","poll_failed","snapshot_failed" -> msg;
            default -> "redacted";
        };
    }

    @Override public String format(ILoggingEvent e) {
        try {
            var fields = new LinkedHashMap<String,Object>();
            fields.put("timestamp",e.getTimeStamp());
            fields.put("level",e.getLevel().toString());
            fields.put("event",event(e));
            if ("webhook".equals(fields.get("event")) && e.getArgumentArray()[1] instanceof String status
                    && Set.of("enqueued","duplicate_delivery","duplicate_active_job","replay_suspected",
                            "foreign_repo","ignored_event","ignored_action","self_generated","invalid_payload","pong","persistence_failed",
                            "temporarily_unavailable","bot_sender").contains(status)) fields.put("status",status);
            var m = e.getMDCPropertyMap();
            for (String key : List.of("jobId","runId","proposalId","executionId"))
                if (m.getOrDefault(key,"").matches(UUID_PATTERN)) fields.put(key,m.get(key));
            if (m.containsKey("deliveryId")) fields.put("deliveryId",delivery(m.get("deliveryId")));
            for (String key : List.of("issueNumber","attempt","generation"))
                if (m.getOrDefault(key,"").matches("[0-9]{1,19}")) fields.put(key,Long.parseLong(m.get(key)));
            if (e.getArgumentArray()!=null && "job_finalized".equals(fields.get("event"))
                    && e.getArgumentArray()[2] instanceof Boolean ok) fields.put("success",ok);
            return JSON.writeValueAsString(fields) + "\n";
        } catch (RuntimeException invalid) { return "{\"event\":\"redacted\"}\n"; }
    }

    public static final class Attended extends SafeLog {
        @Override public String format(ILoggingEvent e) {
            if (STORE.equals(e.getLoggerName()) && e.getMessage()!=null && e.getMessage().startsWith("event=outcome "))
                return "M8|" + e.getLevel() + "|" + STORE + "|" + event(e) + "\n";
            return super.format(e);
        }
    }
}
