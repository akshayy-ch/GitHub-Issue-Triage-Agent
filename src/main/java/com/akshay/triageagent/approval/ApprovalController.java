package com.akshay.triageagent.approval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.akshay.triageagent.agent.Json;
import com.akshay.triageagent.agent.SnapshotHash;
import com.akshay.triageagent.approval.Confirmations.Selection;
import com.akshay.triageagent.approval.ReviewStore.Proposal;
import com.akshay.triageagent.github.GithubResponses.Issue;
import com.akshay.triageagent.github.GithubResponses.Label;
import com.akshay.triageagent.queue.FatalException;
import com.akshay.triageagent.queue.RateLimitedException;
import com.akshay.triageagent.queue.RetryableException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import static com.akshay.triageagent.approval.ReviewPolicy.invalid;

@Controller
@Profile("api")
final class ApprovalController {
    private final ActionStore actions;
    private final Reviewers reviewers;
    private final ReviewPolicy policy;
    private final ReviewStore store;
    private final Confirmations confirmations;

    ApprovalController(Reviewers reviewers, ReviewPolicy policy, ReviewStore store, Confirmations confirmations, ActionStore actions) {
        this.actions = actions;
        this.reviewers = reviewers;
        this.policy = policy;
        this.store = store;
        this.confirmations = confirmations;
    }

    @GetMapping("/review-denied")
    @ResponseStatus(HttpStatus.FORBIDDEN)
    String denied(Model model) {
        model.addAttribute("message", "Sign in with an authorized GitHub account to review proposals.");
        return "review-message";
    }

    private static final List<String> STATES = List.of("PENDING_APPROVAL", "ALL", "APPROVED",
            "EXECUTED", "EXECUTION_FAILED", "REJECTED", "STALE", "SUPERSEDED");

    private void workspace(Model model) {
        model.addAttribute("login", reviewers.current().login());
        model.addAttribute("repo", policy.repo());
    }

    @GetMapping("/approvals")
    String dashboard(@RequestParam(defaultValue = "0") int page,
                     @RequestParam(defaultValue = "PENDING_APPROVAL") String status,
                     @RequestParam(defaultValue = "") String q, Model model) {
        workspace(model);
        if (page < 0 || page > 10000 || !STATES.contains(status) || q.length() > 96
                || q.chars().anyMatch(Character::isISOControl)) throw invalid();
        String query = policy.clean(q.strip());
        var counts = store.counts(policy.repo());
        boolean pending = status.equals("PENDING_APPROVAL") && query.isEmpty();
        var rows = pending ? store.page(policy.repo(), page)
                : store.proposals(policy.repo(), page, status, query, 21);
        rows.forEach(this::redact);
        model.addAttribute("counts", counts);
        model.addAttribute("rows", rows.stream().limit(20).toList());
        model.addAttribute("next", page < 10000 && (pending
                ? (page + 1) * 20 < ((Number) counts.get("pending")).longValue() : rows.size() > 20));
        model.addAttribute("page", page);
        model.addAttribute("states", STATES);
        model.addAttribute("status", status);
        model.addAttribute("q", query);
        return "approvals";
    }

    @GetMapping("/approvals/overview")
    String overview(Model model) {
        workspace(model);
        var rows = store.proposals(policy.repo(), 0, "ALL", "", 6);
        rows.forEach(this::redact);
        model.addAttribute("counts", store.counts(policy.repo()));
        model.addAttribute("rows", rows);
        events(0, 5, model);
        return "overview";
    }

    @GetMapping("/approvals/activity")
    String activity(@RequestParam(defaultValue = "0") int page, Model model) {
        workspace(model);
        if (page < 0 || page > 10000) throw invalid();
        events(page, 21, model);
        return "activity";
    }

    private void events(int page, int limit, Model model) {
        var events = store.activity(policy.repo(), page, limit);
        events.forEach(this::redact);
        model.addAttribute("events", events.stream().limit(20).toList());
        model.addAttribute("page", page);
        model.addAttribute("next", page < 10000 && events.size() > 20);
    }

    @GetMapping("/approvals/getting-started")
    String guide(Model model) {
        workspace(model);
        return "getting-started";
    }

    @GetMapping("/approvals/evaluations")
    String evaluations(Model model) {
        workspace(model);
        return "evaluations";
    }

    private void redact(Map<String, Object> row) {
        row.replaceAll((key, value) -> value instanceof String text ? policy.clean(text) : value);
    }

    @PostMapping("/executions/{id}/retry")
    String retry(@PathVariable UUID id, HttpServletRequest request) {
        reviewers.current();
        return "redirect:/approvals/" + actions.retry(id,generation(request)) + "/executions";
    }

    @PostMapping("/executions/{id}/reconcile")
    String reconcile(@PathVariable UUID id, HttpServletRequest request) {
        reviewers.current();
        return "redirect:/approvals/" + actions.reconcile(id,generation(request)) + "/executions";
    }

    private static long generation(HttpServletRequest request) {
        validate(request,Set.of("lease_version","_csrf"));
        String value = required(request,"lease_version");
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw invalid();
        try { return Long.parseLong(value); }
        catch (NumberFormatException overflow) { throw invalid(); }
    }

    private Map<String,Object> display(Proposal p, Map<String,Object> row) {
        var safe = new java.util.HashMap<>(row);
        String url = "https://github.com/" + policy.repo() + "/issues/" + p.number() + "#issuecomment-";
        if (!"POST_COMMENT".equals(row.get("action_type")) || !"SUCCEEDED".equals(row.get("status"))
                || !(row.get("external_ref") instanceof String ref)
                || !ref.matches(java.util.regex.Pattern.quote(url)+"[1-9][0-9]{0,18}")) safe.put("external_ref",null);
        String code = String.valueOf(row.get("error_class"));
        String reason = switch (code) {
            case "OUTCOME_UNKNOWN" -> "Check GitHub. Reconciliation only reads comments and never posts.";
            case "RECONCILE" -> "Read-only comment check requested. The previous outcome remains unknown.";
            case "ISSUE_UNAVAILABLE" -> "GitHub could not return this issue. Check deletion, transfer and repository access.";
            case "STALE" -> "Issue changed or is no longer eligible. Request fresh triage.";
            case "INTEGRITY" -> "Approval verification failed. Investigate before reapproval.";
            case "MALFORMED" -> "GitHub returned an invalid response.";
            case "RATE_LIMITED" -> "GitHub requested a delay.";
            case "EXPIRED" -> "Lease expired or attempts exhausted.";
            case "CONFLICT" -> "An exclusive label conflicts with this change.";
            case "FATAL" -> "Check repository access, account and permissions.";
            case "RETRYABLE" -> "Temporary GitHub failure. A write may have succeeded.";
            default -> "";
        };
        safe.put("reconcile","OUTCOME_UNKNOWN".equals(code) && "DEAD_LETTER".equals(row.get("status"))
                && "POST_COMMENT".equals(row.get("action_type")));
        safe.put("retry", "EXECUTION_FAILED".equals(p.status()) && "DEAD_LETTER".equals(row.get("status"))
                && !reason.isEmpty() && !Set.of("STALE","INTEGRITY","OUTCOME_UNKNOWN","RECONCILE").contains(code));
        String note = String.valueOf(row.get("last_error"));
        boolean pendingEffect = "POST_COMMENT".equals(row.get("action_type"))
                && !"SUCCEEDED".equals(row.get("status"))
                && (Set.of("DISPATCHING","OUTCOME_UNKNOWN","RECONCILE").contains(code)
                    || note.equals("POSSIBLE") || note.endsWith(":POSSIBLE"));
        safe.put("possibleEffect",pendingEffect);
        safe.put("throttled","RATE_LIMITED".equals(code) || note.startsWith("RATE_LIMITED"));
        if ("SUCCEEDED".equals(row.get("status"))) reason = switch (note) {
            case "CONTENT_DIVERGED" -> "CONTENT_DIVERGED - The existing comment differs from the approved text.";
            case "DUPLICATE_EFFECT" -> "Multiple execution comments found. Review duplicates on GitHub.";
            case "DUPLICATE_DIVERGED" -> "CONTENT_DIVERGED - Multiple execution comments found with changed text.";
            default -> reason;
        };
        safe.put("summary", !reason.isEmpty() ? ("null".equals(code) ? "" : code+" - ")+reason
                : note.matches("(ADDED|NO_OP)_DROPPED_[0-5]") ? note.replace('_',' ') : "");
        safe.remove("last_error");
        safe.remove("error_class");
        return safe;
    }

    @GetMapping("/approvals/{id}/executions")
    String executions(@PathVariable UUID id, Model model) {
        workspace(model);
        var p = store.read(policy.repo(), id, false);
        model.addAttribute("proposal", p);
        model.addAttribute("rows", store.executions(p.id()).stream().map(row -> display(p,row)).toList());
        return "executions";
    }

    @GetMapping("/approvals/{id}")
    String detail(@PathVariable UUID id, Model model) {
        reviewers.current();
        var p = store.read(policy.repo(), id, false);
        if (!p.status().equals("PENDING_APPROVAL")) return render(p, null, List.of(), null, model);
        try {
            var labels = policy.labels();
            return render(p, policy.current(p), labels, new Selection(p.labels(), policy.clean(p.comment())), model);
        } catch (RetryableException | FatalException | RateLimitedException | ResponseStatusException unavailable) {
            model.addAttribute("warning", "Cannot verify this issue. Only rejection is available.");
            return render(p, null, List.of(), null, model);
        }
    }

    private String render(Proposal p, Issue issue, List<String> labels, Selection actions, Model model) {
        var fields = new java.util.LinkedHashMap<>(p.details());
        redact(fields);
        var tools = store.tools(p.run());
        tools.forEach(this::redact);
        model.addAttribute("proposal", p);
        model.addAttribute("fields", fields);
        model.addAttribute("tools", tools);
        workspace(model);
        evidence(p.evidence(), model);
        if (p.details().get("validation_notes") instanceof String notes) {
            var reasons = new ArrayList<String>();
            for (var note : Json.parse(notes, 131072)) {
                String field = note.path("field").asString("");
                String code = note.path("code").asString("");
                if (!code.isBlank()) reasons.add(policy.clean(field + " · " + code));
            }
            model.addAttribute("notes", reasons);
        }
        model.addAttribute("labels", labels);
        model.addAttribute("storedLabels", p.labels().stream().map(policy::clean).toList());
        model.addAttribute("storedComment", policy.clean(p.comment()));
        if (issue != null) {
            if (!labels.containsAll(p.labels()) && !model.containsAttribute("warning")) {
                model.addAttribute("warning", "Some proposed labels are no longer available. Review the current choices.");
            }
            model.addAttribute("stale", !SnapshotHash.review(issue).equals(p.snapshot()));
            model.addAttribute("title", policy.clean(issue.title()));
            model.addAttribute("body", policy.clean(issue.body()));
            model.addAttribute("state", issue.state());
            model.addAttribute("currentLabels", issue.labels().stream().map(Label::name).map(policy::clean).toList());
            if ("open".equals(issue.state())) model.addAttribute("actions", actions);
        }
        return "proposal";
    }

    private void evidence(String json, Model model) {
        var issues = new ArrayList<String>();
        var code = new ArrayList<String>();
        if (json != null) {
            var citations = Json.parse(json, 131072);
            for (var item : citations) {
                String ref = policy.clean(item.path("ref").asString(""));
                if (item.path("type").asString("").equals("ISSUE") && ref.matches("[1-9][0-9]{0,9}")) {
                    issues.add(ref);
                } else if (item.path("type").asString("").equals("CODE")) {
                    code.add(ref + " · lines " + item.path("lineStart").asInt() + "–" + item.path("lineEnd").asInt());
                }
            }
        }
        model.addAttribute("issues", issues);
        model.addAttribute("code", code);
    }

    @PostMapping("/approvals/{id}/reject")
    String reject(@PathVariable UUID id, HttpServletRequest request, RedirectAttributes flash) {
        var actor = reviewers.current();
        validate(request, Set.of("revision", "reason", "_csrf"));
        var p = pending(id, request);
        store.reject(p, actor, policy.reason(required(request, "reason")));
        flash.addFlashAttribute("notice", "Proposal rejected. No actions were queued.");
        return "redirect:/approvals";
    }

    @PostMapping("/approvals/{id}/{operation:save|approve}")
    String submit(@PathVariable UUID id, @PathVariable String operation, HttpServletRequest request,
                  HttpServletResponse response, Model model, RedirectAttributes flash) {
        var actor = reviewers.current();
        boolean approve = operation.equals("approve");
        validate(request, approve ? Set.of("revision", "labels", "comment", "ticket", "_csrf")
                : Set.of("revision", "labels", "comment", "_csrf"));
        var p = pending(id, request);
        var labels = policy.labels();
        var selected = request.getParameterValues("labels");
        var comment = required(request, "comment").replace("\r\n", "\n");
        var actions = policy.sanitize(p, labels, selected == null ? List.of() : List.of(selected), comment);
        if (!actions.comment().equals(comment)) {
            store.recordConflict();
            response.setStatus(409);
            model.addAttribute("warning", "Comment changed for safety. Review the sanitized draft and submit again.");
            return render(p, policy.current(p), labels, actions, model);
        }
        if (!approve) {
            store.save(p, actions);
            flash.addFlashAttribute("notice", "Edits saved. Approval is still required.");
            return "redirect:/approvals/" + id;
        }
        var issue = policy.current(p);
        policy.eligible(issue, actions);
        UUID ticket = null;
        if (request.getParameter("ticket") != null) {
            String value = required(request, "ticket");
            if (!value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw invalid();
            ticket = UUID.fromString(value);
        } else if (!SnapshotHash.review(issue).equals(p.snapshot())) {
            store.recordConflict();
            response.setStatus(409);
            model.addAttribute("ticket", confirmations.issue(ReviewStore.binding(p, actor, issue, actions)));
            return render(p, issue, labels, actions, model);
        }
        store.approve(p, actor, issue, actions, ticket);
        flash.addFlashAttribute("notice", "Approved. Check each action below for its execution status.");
        return "redirect:/approvals/" + id + "/executions";
    }

    private Proposal pending(UUID id, HttpServletRequest request) {
        var p = store.read(policy.repo(), id, false);
        try {
            p.pending(Integer.parseInt(required(request, "revision")));
        } catch (NumberFormatException ignored) { throw invalid(); }
        return p;
    }

    private static String required(HttpServletRequest request, String key) {
        var value = request.getParameter(key);
        if (value == null) throw invalid();
        return value;
    }

    private static void validate(HttpServletRequest request, Set<String> allowed) {
        if (request.getQueryString() != null) throw invalid();
        request.getParameterMap().forEach((name, values) -> {
            if (!allowed.contains(name) || (!name.equals("labels") && values.length != 1)) throw invalid();
        });
    }

    @ExceptionHandler(ResponseStatusException.class)
    String error(ResponseStatusException error, HttpServletResponse response, Model model) {
        response.setStatus(error.getStatusCode().value());
        if (response.getStatus()==409) store.recordConflict();
        model.addAttribute("message", switch (response.getStatus()) {
            case 409 -> "Review conflict. Reload the proposal and review the latest issue and actions.";
            case 404 -> "Proposal unavailable.";
            default -> "Invalid submission. Check the labels, comment, reason and selected actions.";
        });
        return "review-message";
    }

    @ExceptionHandler({RetryableException.class, FatalException.class, RateLimitedException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    String unavailable(Model model) {
        model.addAttribute("message", "GitHub unavailable. No decision was recorded. Try again later.");
        return "review-message";
    }
}
