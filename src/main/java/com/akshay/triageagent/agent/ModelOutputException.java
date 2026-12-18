package com.akshay.triageagent.agent;

import com.akshay.triageagent.queue.FatalException;

public final class ModelOutputException extends FatalException {
    enum Reason {
        FINISH_LIMIT("Shorten the answer to avoid truncation."),
        CALL_FORBIDDEN("No tools are allowed on this turn."),
        CALL_COUNT("Multiple calls are forbidden. Use only existing evidence."),
        ID_INVALID("The call identifier was invalid. Use no new references."),
        TOOL_UNKNOWN("The tool was unknown. Use only prior results."),
        TOOL_UNAVAILABLE("The tool is unavailable. Do not retry it."),
        TOOL_TYPE("The call type was invalid. Answer directly."),
        TOOL_ARGUMENTS("Invalid arguments. Do not assume any search succeeded."),
        ANSWER_SIZE("Return a shorter object."),
        ANSWER_JSON("Use one JSON object without fences, duplicate keys or trailing text."),
        ANSWER_SCHEMA("Check all eight required keys and exact types. draftComment must be a string."),
        CONFIDENCE_INVALID("Use LOW, MEDIUM or HIGH for confidence."),
        EVIDENCE_SHAPE("Use exact evidence keys and types. Omit unsupported references."),
        SUMMARY_EMPTY("Write a short nonblank plain text summary."),
        RATIONALE_EMPTY("Write a short nonblank plain text rationale."),
        DRAFT_EMPTY("Supply plain text draftComment or request human review with an empty string.");

        final String guidance;
        Reason(String guidance) { this.guidance=guidance; }
    }

    final Reason reason;
    ModelOutputException() { this(Reason.ANSWER_SCHEMA); }
    ModelOutputException(Reason reason) { this.reason=reason; }
}
