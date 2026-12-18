package com.akshay.triageagent.queue;

import java.util.List;
import com.akshay.triageagent.snapshot.RepositorySnapshotManager;
import java.util.function.Supplier;

import com.akshay.triageagent.agent.*;
import com.akshay.triageagent.config.AgentProperties;
import com.akshay.triageagent.github.*;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;

record GeminiProcessor(JobQueue jobs, JdbcTemplate jdbc, GithubReader reader, AgentLoop loop,
                       AgentProperties limits, Pricing pricing, Redactor redactor, List<String> bots,
                       RepositorySnapshotManager snapshots,
                       List<List<String>> groups)
        implements TriageProcessor {

    @Override public Runnable process(JobContext job) {
        job.check();
        // Both the configured reader and the V10 event tuple are immutable.
        if (job.repository()==null || !com.akshay.triageagent.config.RepositoryProperties.validFullName(job.repository())
                || !job.repository().equalsIgnoreCase(reader.repository()))
            throw new RepositoryMismatch();
        if (job.issueNumber() == null) throw new FatalException();
        GithubResponses.Issue issue;
        String reason;
        try {
            issue = read(job, "ISSUE_PROTOCOL", () -> reader.getIssue(job.issueNumber()));
            job.check();
            reason = SkipRules.reason(issue, bots, limits.maintainerAssociations());
        } catch (GithubFailure failure) {
            if (failure.resourceUnavailable()) return skip(job, "issue_gone");
            throw failure;
        } catch (MalformedResponse incomplete) {
            throw protocol(job, "ISSUE_PROTOCOL");
        }
        if (reason != null) return skip(job, reason);
        var labels = read(job, "LABEL_PROTOCOL", reader::listLabels);
        job.check();
        try (var handle=snapshots==null ? null : snapshots.acquire()) {
            String sha=handle==null ? null : handle.sha();
            var prompts=Prompts.build(issue,labels,redactor,limits,pricing,sha,groups,job.repository());
            var store=new RunStore(jdbc,jobs,job,pricing);
            var id=store.start(issue,prompts,limits.promptVersion(),sha);
            MDC.put("runId",id.toString());
            org.slf4j.LoggerFactory.getLogger(getClass()).info("Run snapshot run={} pinned={}",id,sha!=null);
            var context=new RunContext(id,job,limits,pricing,store,handle,job.repository());
            var result=answer(context,prompts);
            String hash=SnapshotHash.review(issue);
            return () -> store.stage(context,hash,result);
        }
    }

    private ValidatedResult answer(RunContext context,Prompts prompts) {
        try {
            return loop.execute(context,prompts,groups);
        } catch (RunLimit exhausted) {
            context.job.check();
            if (exhausted.integrityFailure()) throw exhausted;
            return ValidatedResult.human(exhausted.reason());
        }
    }

    private <T> T read(JobContext job, String category, Supplier<T> request) {
        job.check();
        try {
            return request.get();
        } catch (MalformedResponse invalid) {
            throw protocol(job, category);
        }
    }

    private RuntimeException protocol(JobContext job, String category) {
        String last = jobs.guarded(job, () -> jdbc.queryForObject(
                "SELECT last_error FROM triage_jobs WHERE id=?", String.class, job.jobId()));
        return category.equals(last) ? new FatalException() : new SnapshotFailure(category);
    }

    private Runnable skip(JobContext job, String reason) {
        return () -> {
            jobs.finalizeAgent(job, reason, () -> {});
            LoggerFactory.getLogger(GeminiProcessor.class).atInfo().addKeyValue("reason", reason).log("Issue skipped");
        };
    }
}
