package com.akshay.triageagent.approval;

import java.util.*;
import com.akshay.triageagent.observability.Correlation;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.akshay.triageagent.agent.*;
import com.akshay.triageagent.approval.ActionStore.*;
import com.akshay.triageagent.config.*;
import com.akshay.triageagent.github.*;
import com.akshay.triageagent.github.GithubResponses.*;
import com.akshay.triageagent.queue.*;
import com.akshay.triageagent.sanitization.DraftSanitizer;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

@Component
@Profile("executor")
@ConditionalOnBooleanProperty(name="triage.executor.enabled")
final class ActionExecutor implements AutoCloseable {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ActionExecutor.class);
    private final ActionStore store;
    private final GithubWriter writer;
    private final AgentProperties settings;
    private final long account;
    private final long heartbeat;
    private final List<String> bots;
    private final List<List<String>> groups;
    private final DraftSanitizer sanitizer;
    private final String owner = "executor-" + UUID.randomUUID();
    private final ScheduledThreadPoolExecutor workers = new ScheduledThreadPoolExecutor(3,
            Thread.ofPlatform().name("action-",0).factory());
    private final ScheduledThreadPoolExecutor beats = new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("action-heartbeat-",0).factory());
    private final AtomicBoolean closing = new AtomicBoolean();
    private volatile boolean abandoned;
    private com.akshay.triageagent.observability.PollHealth polls = new com.akshay.triageagent.observability.PollHealth();

    @org.springframework.beans.factory.annotation.Autowired
    void pollHealth(com.akshay.triageagent.observability.PollHealth health) { polls = health; }

    ActionExecutor(ActionStore store, GithubWriter writer, AgentProperties settings, QueueProperties queue,
                   CredentialProperties credentials, RepositoryProperties repository, Environment env,
                   @Value("${triage.executor.account-id}") long account) {
        if (account<=0) throw new IllegalArgumentException("Expected positive executor account ID");
        this.store = store;
        this.writer = writer;
        this.settings = settings;
        this.account = account;
        heartbeat = queue.heartbeatInterval().toMillis();
        if (heartbeat<1 || heartbeat>=queue.leaseDuration().toMillis() || queue.leaseDuration().toMillis()>86_400_000)
            throw new IllegalArgumentException("Require 1ms <= heartbeat < lease <= 1 day");
        beats.setRemoveOnCancelPolicy(true);
        var binder = Binder.get(env);
        bots = binder.bind("triage.bot-logins", Bindable.listOf(String.class)).orElse(List.of());
        groups = binder.bind("triage.agent.exclusive-label-groups", Bindable.listOf(String.class)).orElse(List.of())
                .stream().map(g -> Arrays.stream(g.split(",")).map(String::strip).toList()).toList();
        sanitizer = new DraftSanitizer(repository.fullName(),new Redactor(credentials.githubExecutionToken())::clean);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        workers.scheduleWithFixedDelay(() -> safely(store::recover),0,10000,MILLISECONDS);
        for (int i=0;i<2;i++) {
            int lane = i;
            workers.scheduleWithFixedDelay(() -> safely(() -> poll(lane)),0,500,MILLISECONDS);
        }
    }

    private void safely(Runnable task) {
        try (var root = new Correlation(Map.of())) { task.run(); }
        catch (RuntimeException ex) { LOG.warn("event=executor_interrupted category={}",ex.getClass().getSimpleName()); }
    }

    private void poll(int lane) {
        if (closing.get()) return;
        Lease lease = store.claim(owner);
        polls.completed(lane,lease!=null,1);
        if (lease==null) return;
        try {
            var fields = store.context(lease);
            try (var scope = new Correlation(fields)) { process(lease, fields); }
        } finally { polls.released(lane); }
    }

    private void process(Lease lease, Map<String,String> fields) {
        var lost = new AtomicBoolean();
        var beat = beats.scheduleWithFixedDelay(() -> {
            try (var scope = new Correlation(fields)) { store.heartbeat(lease); }
            catch (RuntimeException ex) { lost.set(true); throw ex; }
        },heartbeat,heartbeat,MILLISECONDS);
        try { execute(lease,lost); }
        finally { beat.cancel(false); }
    }

    @Override
    @EventListener(ContextClosedEvent.class)
    public void close() {
        polls.stop();
        if (!closing.compareAndSet(false,true)) return;
        workers.shutdown();
        try { workers.awaitTermination(30,TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        abandoned = true;
        workers.shutdownNow();
        beats.shutdownNow();
    }

    record Result(String note, String url) {}
    private static final class Uncertain extends RuntimeException {
        private final RuntimeException failure;
        private final RateLimitedException guidance;

        Uncertain(RuntimeException failure) { this(failure,null); }

        Uncertain(RuntimeException failure, RateLimitedException guidance) {
            this.failure = failure;
            this.guidance = guidance;
        }
    }
    private static final class Unavailable extends RuntimeException {}
    static final class Conflict extends RuntimeException {}

    void execute(Lease l, AtomicBoolean lost) {
        Result result;
        try {
            Work w = store.load(l);
            if (l.readOnly()) {
                if (!w.type().equals("POST_COMMENT")) throw new Integrity();
                if (writer.accountId()!=account) throw new FatalException();
                result = reconcile(w.manifest());
                if (result==null) throw new Uncertain(new RetryableException());
            } else result = w.type().equals("POST_COMMENT") ? comment(l,w,lost) : labels(l,w,lost);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (Lost expired) {
            LOG.warn("event=lease_lost execution={}",l.target().id());
            return;
        } catch (RuntimeException failure) {
            var cause = failure instanceof Uncertain unknown ? unknown.failure : failure;
            String code = switch (cause) {
                case Unavailable ignored -> "ISSUE_UNAVAILABLE";
                case Integrity ignored -> "INTEGRITY";
                case Stale ignored -> "STALE";
                case Conflict ignored -> "CONFLICT";
                case RateLimitedException ignored -> "RATE_LIMITED";
                case MalformedResponse ignored -> "MALFORMED";
                case RetryableException ignored -> "RETRYABLE";
                case FatalException ignored -> "FATAL";
                default -> throw failure;
            };
            RateLimitedException guidance = switch (failure) {
                case Uncertain unknown -> unknown.guidance;
                case RateLimitedException throttle -> throttle;
                default -> null;
            };
            if (!lost.get() && !abandoned) store.finish(l,code,
                    failure instanceof Uncertain ? "POSSIBLE" : null,null,guidance);
            return;
        }
        if (!lost.get() && !abandoned) store.finish(l,null,result.note,result.url,null);
    }

    private Issue fresh(Work w) {
        if (w.stale()) throw new Stale();
        var m = w.manifest();
        Issue issue;
        try { issue = writer.issue(m.issue()); }
        catch (GithubFailure unavailable) {
            if (unavailable.resourceUnavailable()) throw new Unavailable();
            throw unavailable;
        }
        if (issue.id()!=w.issueId() || issue.number()!=m.issue()
                || !base(m).equalsIgnoreCase(issue.url()) || !"open".equals(issue.state())
                || !m.approvedContentHash().equals(SnapshotHash.content(issue))) throw new Stale();
        var context = new Issue(issue.id(),issue.number(),issue.title(),issue.body(),issue.state(),issue.updatedAt(),
                issue.author(),issue.authorAssociation(),List.of(),issue.url());
        if (SkipRules.reason(context,bots,settings.maintainerAssociations())!=null) throw new Stale();
        return issue;
    }

    private static String base(ApprovedManifest m) {
        return "https://github.com/"+m.repository()+"/issues/"+m.issue();
    }

    private void guard(Lease l, Work expected, AtomicBoolean lost) {
        Work actual = store.load(l);
        if (actual.stale()) throw new Stale();
        if (!expected.equals(actual)) throw new Integrity();
        if (abandoned || lost.get() || Thread.currentThread().isInterrupted()) throw new Lost();
    }

    private Result labels(Lease l, Work w, AtomicBoolean lost) {
        var m = w.manifest();
        if (w.stale()) throw new Stale();
        if (writer.accountId()!=account) throw new FatalException();
        var allowed = writer.repositoryLabels().stream().map(Label::name).toList();
        var retained = m.labels().stream().filter(allowed::contains)
                .filter(n -> allowed.stream().filter(n::equalsIgnoreCase).count()==1).toList();
        var existing = fresh(w).labels().stream().map(Label::name).toList();
        var add = retained.stream().filter(n -> existing.stream().noneMatch(n::equalsIgnoreCase)).toList();
        try { ReviewPolicy.exclusive(groups,add,existing); }
        catch (org.springframework.web.server.ResponseStatusException conflict) { throw new Conflict(); }
        guard(l,w,lost);
        if (!add.isEmpty()) {
            var applied = writer.addLabels(m.issue(),add).stream().map(Label::name).toList();
            if (!applied.containsAll(add)) throw new MalformedResponse();
        }
        return new Result((add.isEmpty() ? "NO_OP" : "ADDED")+"_DROPPED_"+(m.labels().size()-retained.size()),null);
    }

    private Result comment(Lease l, Work w, AtomicBoolean lost) throws InterruptedException {
        var m = w.manifest();
        if (w.stale() && l.version()==1) throw new Stale();
        if (l.version()>1) Thread.sleep(5000);
        if (writer.accountId()!=account) throw new FatalException();
        var existing = reconcile(m);
        if (existing!=null) return existing;
        if (w.stale()) throw new Stale();
        try {
            var refs = new ReviewPolicy.References(w.sha(),Json.parse(w.evidence()==null ? "[]" : w.evidence(),262144));
            if (!m.comment().equals(sanitizer.sanitize(m.comment(),refs))) throw new Integrity();
        } catch (RuntimeException unsafe) { throw new Integrity(); }
        String body = m.comment()+"\n\n"+m.marker();
        fresh(w);
        guard(l,w,lost);
        store.armPost(l,w);
        if (abandoned || lost.get() || Thread.currentThread().isInterrupted()) throw new Lost();
        try {
            var posted = writer.postComment(m.issue(),body);
            if (!own(posted,m) || !body.equals(posted.body())) throw new MalformedResponse();
            return link(m,posted);
        } catch (RetryableException | FatalException uncertain) {
            if (uncertain instanceof GithubFailure) throw uncertain;
            Thread.sleep(5000);
            try {
                store.load(l);
                var found = reconcile(m);
                if (found!=null) return found;
            } catch (Integrity invalid) {
                throw new Uncertain(invalid);
            } catch (RateLimitedException throttle) {
                // Preserve the charged POST outcome. The GET contributes only a deadline.
                throw new Uncertain(uncertain,throttle);
            } catch (RetryableException | FatalException unavailable) {
                LOG.warn("event=reconciliation outcome=unavailable execution={}",l.target().id());
            }
            throw new Uncertain(uncertain);
        }
    }

    private boolean own(Comment c, ApprovedManifest m) {
        return c.author()!=null && c.author().id()==account && c.body().contains(m.marker());
    }

    private Result reconcile(ApprovedManifest m) {
        var comments = writer.listComments(m.issue());
        // Pagination can show the same ID on both sides of an edit.
        var byId = new LinkedHashMap<Long,List<Comment>>();
        for (var c : comments) byId.computeIfAbsent(c.id(), ignored -> new ArrayList<>()).add(c);
        var found = new ArrayList<Comment>();
        String expected = m.comment()+"\n\n"+m.marker();
        boolean changed = false;
        for (var copies : byId.values()) {
            if (copies.stream().noneMatch(c -> c.body().contains(m.marker()))) continue;
            var author = copies.getFirst().author();
            if (author==null || copies.stream().anyMatch(c -> c.author()==null || c.author().id()!=author.id()))
                throw new MalformedResponse();
            if (author.id()!=account) continue;
            found.add(copies.getFirst());
            if (copies.stream().anyMatch(c -> !expected.equals(c.body()))) changed = true;
        }
        LOG.info("event=reconciliation proposal={} matches={}",m.proposalId(),found.size());
        if (found.isEmpty()) return null;
        String warning = found.size()>1 ? (changed ? "DUPLICATE_DIVERGED" : "DUPLICATE_EFFECT")
                : changed ? "CONTENT_DIVERGED" : null;
        return new Result(warning,link(m,found.getFirst()).url());
    }

    private Result link(ApprovedManifest m, Comment c) {
        return new Result(null,base(m)+"#issuecomment-"+c.id());
    }
}
