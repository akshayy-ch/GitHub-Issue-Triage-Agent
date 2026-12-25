package com.akshay.triageagent.config;

import java.util.ArrayList;
import java.util.List;

import com.akshay.triageagent.config.FlywaySchemaRequirement.Entry;
import org.junit.jupiter.api.Test;

import static com.akshay.triageagent.config.FlywaySchemaRequirement.classify;
import static com.akshay.triageagent.config.SchemaRequirement.State.*;
import static org.assertj.core.api.Assertions.assertThat;

class FlywaySchemaRequirementTests {
    private static final List<Entry> RELEASE = List.of(
            sql(1, "1", "V1__webhook_deliveries.sql"),
            sql(2, "2", "V2__triage_jobs.sql"),
            sql(3, "3", "V3__triage_runs.sql"),
            sql(4, "4", "V4__tool_invocations.sql"),
            sql(5, "5", "V5__proposed_actions.sql"),
            sql(6, "6", "V6__action_executions.sql"),
            sql(7, "7", "V7__model_invocations.sql"),
            sql(8, "8", "V8__accounting_integrity.sql"),
            sql(9, "9", "V9__issue_proposal_staging.sql"),
            sql(10, "10", "V10__event_order_immutability.sql"),
            sql(11,"11","V11__operational_accounting.sql"),
            sql(12,"12","V12__operations_state.sql"));

    @Test
    void onlyTheCompleteOrderedReleaseSatisfiesHistory() {
        for (int length = 0; length < RELEASE.size(); length++) {
            assertThat(classify(RELEASE.subList(0, length))).isEqualTo(INCOMPLETE);
        }
        assertThat(classify(RELEASE)).isEqualTo(READY);
        var newer = new ArrayList<>(RELEASE);
        newer.add(sql(13, "13", "V13__future.sql"));
        assertThat(classify(newer)).isEqualTo(FAILED);
    }

    @Test
    void acceptsOnlyTheSuccessfulUnversionedSchemaMarkerAsBookkeeping() {
        var entries = new ArrayList<>(RELEASE);
        var marker = new Entry(0, null, "SCHEMA", "public", true);
        assertThat(classify(List.of(marker))).isEqualTo(INCOMPLETE);
        entries.addFirst(marker);
        assertThat(classify(entries)).isEqualTo(READY);
        entries.add(new Entry(13, null, "SQL", "R__unknown.sql", true));
        assertThat(classify(entries)).isEqualTo(FAILED);
        assertThat(classify(List.of(new Entry(0, null, "SCHEMA", "public", false)))).isEqualTo(FAILED);
    }

    @Test
    void rejectsBrokenPrefixesImmediately() {
        var first = RELEASE.getFirst();
        for (Entry invalid : List.of(sql(2, "1", first.script()), RELEASE.get(2),
                sql(2, "2", "other.sql"), sql(1, "2", "V2__triage_jobs.sql"),
                new Entry(2, "2", "SQL", "V2__triage_jobs.sql", false),
                new Entry(2, "2", "BASELINE", "V2__triage_jobs.sql", true))) {
            assertThat(classify(List.of(first, invalid))).as("second entry %s", invalid).isEqualTo(FAILED);
        }
        assertThat(classify(List.of(RELEASE.get(1), first))).isEqualTo(FAILED);
    }

    private static Entry sql(int rank, String version, String script) {
        return new Entry(rank, version, "SQL", script, true);
    }
}
