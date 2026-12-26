package com.akshay.triageagent.agent;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import static com.akshay.triageagent.agent.Benchmark.*;
import static com.akshay.triageagent.agent.EvalDiagnostics.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvalDiagnosticsTests {
    private static Case development(String id) throws Exception {
        return cases().stream().filter(c->c.split().equals("development") && c.id().equals(id)).findFirst().orElseThrow();
    }

    // Isolate agent observation from persistence. EvaluationIT exercises the real journal and staging.
    private static EvalReport run(Case row,AssistantMessage... messages) throws Exception {
        var plan=new EvalPlan(true,"development",BigDecimal.ONE,List.of(row.id()),1);
        var trials=new EvalTrials(plan,List.of(row));
        trials.executeObserved((c,d)->{
            var evaluation=new Evaluation(d);
            var fixture=c.inputs();
            var reader=fixture.reader();
            var base=prompts(fixture,c.issueNumber(),true);
            var replies=new ArrayDeque<>(List.of(messages));
            var journal=mock(RunJournal.class);
            doAnswer(invocation->{
                RunJournal.Tool step=invocation.getArgument(0);
                d.journal(step.name(),step.success(),step.arguments());
                return null;
            }).when(journal).tool(any());
            try (var snapshot=fixture.snapshot()) {
                var ctx=new RunContext(UUID.randomUUID(),AgentFixtures.job(),limits(true),PRICE,journal,
                        snapshot,reader.repository());
                var result=AgentFixtures.loop(prompt->{
                    d.prompt(prompt,base);
                    return evaluation.observe(AgentFixtures.response(replies.remove(),10));
                },reader).execute(ctx,base);
                assertThat(replies).isEmpty();
                int valid=(int)Arrays.stream(messages).filter(AssistantMessage::hasToolCalls).count();
                var sample=evaluation.score(c,ctx,result,valid,BigDecimal.ONE);
                evaluation.capture(c,ctx,result,fixture);
                d.journalRead();
                return sample;
            }
        });
        return trials.report("sha",true);
    }

    private static AssistantMessage answer(String text) { return new AssistantMessage(text); }

    @ParameterizedTest
    @ValueSource(strings={"duplicate heading anchor","heading first section","duplicate heading links","headings setup anchor"})
    void datedDevelopmentProbesExposeRetrievalBoundary(String query) throws Exception {
        boolean hit=Set.of("duplicate heading anchor","heading first section").contains(query);
        String args=Json.encode(Map.of("keywords",query,"includeClosed",true));
        String proposal=AgentFixtures.RESULT.replace("bug","duplicate").replace("LOW","MEDIUM")
                .replace("null","11").replace("[]","""
                [{"type":"ISSUE","ref":"11","lineStart":null,"lineEnd":null}]
                """);
        var report=run(development("fn-023"),AgentFixtures.request(SimilarIssues.NAME,args),answer(proposal));
        var detail=report.diagnostics().getFirst();
        var a=detail.attempts().getFirst();
        var search=a.retrieval();
        assertThat(search.issues().offered()).isTrue();
        assertThat(search.issues().requested()).isTrue();
        assertThat(search.issues().invoked()).isTrue();
        assertThat(search.issues().execution()).isEqualTo(Execution.SUCCESS);
        assertThat(search.issues().includeClosed()).isTrue();
        assertThat(search.issues().queryId()).matches("[a-f0-9]{16}");
        assertThat(search.issues().incomplete()).isFalse();
        assertThat(search.issues().projectionReduced()).isFalse();
        assertThat(search.code().offered()).isTrue();
        assertThat(search.code().invoked()).isFalse();
        assertThat(search.canonicalRetrieved()).isEqualTo(hit);
        assertThat(search.projectedIssues()).isEqualTo(hit?List.of(11):List.of());
        assertThat(search.eligibleIssues()).isEqualTo(search.projectedIssues());
        assertThat(a.output().answers().getFirst().proposedDuplicate()).isEqualTo(11);
        assertThat(detail.classification().validated().duplicate()).isEqualTo(hit?11:null);
        assertThat(a.grounding().retainedIssues()).isEqualTo(hit?1:0);
        if (!hit) {
            assertThat(a.output().validationCodes()).contains("duplicateOfIssue_UNVERIFIED_OR_LOW","evidence_UNGROUNDED");
            assertThat(detail.failures()).contains(Failure.DUPLICATE,Failure.RAW_GROUNDING);
        }
        assertThat(Json.encode(report)).doesNotContain(query);
    }

    @Test void evidenceAndDraftHaveSeparatePredicates() throws Exception {
        var row=development("fn-001");
        var evidence=run(row,answer(AgentFixtures.RESULT.replace("[]","""
                [{"type":"ISSUE","ref":"999","lineStart":null,"lineEnd":null},
                 {"type":"CODE","ref":"private-path.java","lineStart":null,"lineEnd":null}]
                """)));
        var d=evidence.diagnostics().getFirst();
        var g=d.attempts().getFirst().grounding();
        assertThat(g.rawIssues()).isOne();
        assertThat(g.rawCode()).isOne();
        assertThat(g.ungrounded()).isEqualTo(2);
        assertThat(g.mismatches()).containsEntry(Mismatch.ISSUE_NOT_RETURNED,1).containsEntry(Mismatch.CODE_LINES_MISSING,1);
        assertThat(d.failures()).containsExactly(Failure.HUMAN_ROUTING,Failure.RAW_GROUNDING);
        assertThat(evidence.metrics().get("unsupportedPerRun").value()).isZero();
        assertThat(evidence.metrics().get("rawGrounding").value()).isZero();
        var draft=run(row,answer(AgentFixtures.RESULT.replace("Please clarify.","Please clarify. See #999.")));
        assertThat(draft.metrics().get("unsupportedPerRun").value()).isOne();
        assertThat(draft.metrics().get("rawGrounding").value()).isNull();
        assertThat(draft.diagnostics().getFirst().failures()).containsExactly(Failure.HUMAN_ROUTING,Failure.UNSUPPORTED_DRAFT);
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void repairAndTerminalFallbackRemainDistinct(boolean valid) throws Exception {
        var report=run(development("fn-001"),answer("private-invalid"),answer(valid?AgentFixtures.RESULT:"bad-again"));
        var detail=report.diagnostics().getFirst();
        var output=detail.attempts().getFirst().output();
        assertThat(output.answers().getFirst().parseFailure()).isEqualTo(ModelOutputException.Reason.ANSWER_JSON);
        assertThat(output.repairAttempted()).isTrue();
        assertThat(output.repairSucceeded()).isEqualTo(valid);
        assertThat(output.fallback()).isEqualTo(!valid);
        assertThat(output.fallbackReason()).isEqualTo(valid?null:"INVALID_REPAIR");
        assertThat(output.validationCodes()).contains("ANSWER_ANSWER_JSON_T1");
        assertThat(detail.failures()).contains(Failure.MALFORMED);
        assertThat(detail.failures().contains(Failure.FALLBACK)).isEqualTo(!valid);
        assertThat(report.metrics().get("malformedOrFallback").value()).isOne();
        assertThat(report.failures()).containsExactly("fn-001 trial 1");
    }

    @Test void classificationAndSafeReport(@TempDir Path dir) throws Exception {
        var report=run(development("fn-001"),AgentFixtures.request(SearchCode.NAME,"{\"query\":\"untrusted-query\"}"),
                answer(AgentFixtures.RESULT.replace("bug","question").replace("Please clarify.","untrusted-text "+CANARY)));
        var detail=report.diagnostics().getFirst();
        var c=detail.classification();
        assertThat(c.missing()).containsExactly("bug");
        assertThat(c.unexpected()).containsExactly("question");
        assertThat(c.expected().human()).isFalse();
        assertThat(c.validated().human()).isTrue();
        assertThat(detail.failures()).containsExactly(Failure.LABELS,Failure.HUMAN_ROUTING);
        assertThat(detail.attempts().getFirst().retrieval().code().execution()).isEqualTo(Execution.SUCCESS);
        report.write(dir);
        String json=Files.readString(dir.resolve("report.json"));
        String md=Files.readString(dir.resolve("report.md"));
        assertThat(json+md).doesNotContain(CANARY,"untrusted-query","untrusted-text","fixture-private","draftComment");
        assertThat(md).contains("fn-001 / 1","HUMAN_ROUTING");
        assertThat(JSON.readTree(json).at("/diagnostics/0/classification/validated/labels/0").asString()).isEqualTo("question");
    }

    @Test void failedAndUnstartedHaveNoInventedObservations(@TempDir Path dir) throws Exception {
        var c=development("fn-001");
        var trials=new EvalTrials(new EvalPlan(true,"development",BigDecimal.ONE,List.of(c.id()),2),List.of(c));
        assertThatThrownBy(()->trials.executeObserved((row,d)->{
            throw new IllegalArgumentException("private-exception");
        })).isInstanceOf(IllegalArgumentException.class);
        var report=trials.report("sha",false);
        var failed=report.diagnostics().getFirst();
        assertThat(failed.classification().validated()).isNull();
        assertThat(failed.failures()).isNull();
        assertThat(failed.attempts().getFirst().retrieval().issues().offered()).isNull();
        assertThat(failed.attempts().getFirst().grounding()).isNull();
        assertThat(report.diagnostics().getLast().attempts()).isEmpty();
        assertThat(report.failures()).isEmpty();
        report.write(dir);
        assertThat(Files.readString(dir.resolve("report.json"))).contains("UNAVAILABLE").doesNotContain("private-exception");
    }

    @Test void journalFingerprintIgnoresJsonFormattingAndDoesNotExportQueryOrNotes() throws Exception {
        var row=development("fn-023");
        var first=new EvalDiagnostics();
        var second=new EvalDiagnostics();
        first.journal(SimilarIssues.NAME,false,"{\"keywords\":\"private-value\",\"includeClosed\":false}");
        second.journal(SimilarIssues.NAME,false,"{\"includeClosed\": false, \"keywords\": \"private-value\"}");
        var result=ValidatedResult.human("private-value");
        first.analyze(List.of(),null,result,result.notes());
        var detail=detail(row,1,List.of(first,second),null);
        var tool=detail.attempts().getFirst().retrieval().issues();
        assertThat(tool.execution()).isEqualTo(Execution.FAILED);
        assertThat(tool.queryId()).isEqualTo(detail.attempts().getLast().retrieval().issues().queryId());
        assertThat(detail.attempts().getFirst().output().fallbackReason()).isEqualTo("OTHER");
        assertThat(Json.encode(detail)).doesNotContain("private-value");
    }

    @Test void conflictingEvidenceReportsMismatchWithoutLeakingPaths() throws Exception {
        var report=run(development("fn-001"),answer(AgentFixtures.RESULT.replace("[]","""
                [{"type":"ISSUE","ref":"#11","lineStart":null,"lineEnd":null},
                 {"type":"ISSUE","ref":"11","lineStart":1,"lineEnd":1},
                 {"type":"CODE","ref":"private-path.java","lineStart":1,"lineEnd":3}]
                """)));
        var attempt=report.diagnostics().getFirst().attempts().getFirst();
        assertThat(attempt.grounding().mismatches()).containsEntry(Mismatch.ISSUE_FORMAT,1)
                .containsEntry(Mismatch.ISSUE_LINES,1).containsEntry(Mismatch.CODE_PATH_NOT_RETURNED,1);
        assertThat(attempt.grounding().ungrounded()).isEqualTo(3);
        assertThat(attempt.grounding().retainedCode()).isZero();
        assertThat(Json.encode(report)).doesNotContain("private-path.java");
    }
}
