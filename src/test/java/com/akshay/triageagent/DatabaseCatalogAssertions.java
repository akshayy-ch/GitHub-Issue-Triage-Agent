package com.akshay.triageagent;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

final class DatabaseCatalogAssertions {
    private DatabaseCatalogAssertions() {}

    static void verifyTables(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForList("""
                SELECT tgname::text FROM pg_trigger WHERE NOT tgisinternal AND tgenabled='O'
                    AND tgfoid='public.reject_event_reassignment()'::regprocedure
                """,String.class)).containsExactlyInAnyOrder("immutable_delivery_event","immutable_job_event",
                        "immutable_run_event","immutable_proposal_event");
        assertThat(jdbc.queryForList("""
                SELECT relname FROM pg_class WHERE relnamespace = 'public'::regnamespace AND relkind = 'r'
                """, String.class)).containsExactlyInAnyOrder("flyway_schema_history", "webhook_deliveries",
                "triage_jobs", "triage_runs", "tool_invocations", "proposed_actions", "action_executions", "model_invocations",
                "operational_totals", "operational_state", "alert_state");

        // Verify shared type families without copying all column definitions into the test.
        var columns = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE attname = 'id' AND atttypid = 'uuid'::regtype
                        AND attnotnull AND atthasdef) AS generated_ids,
                    count(*) FILTER (WHERE attname ~ '(_at|_until)$' AND atttypid = 'timestamptz'::regtype) AS instants,
                    count(*) FILTER (WHERE attname IN ('lease_version', 'reviewed_by_github_id')
                        AND atttypid = 'bigint'::regtype) AS wide_ids,
                    count(*) FILTER (WHERE attname IN ('payload_json', 'arguments_json', 'result_json',
                        'validation_notes', 'evidence_json') AND atttypid = 'jsonb'::regtype) AS documents,
                    count(*) FILTER (WHERE attname IN ('proposed_labels', 'final_labels')
                        AND atttypid = 'text[]'::regtype) AS labels,
                    count(*) FILTER (WHERE attname = 'estimated_cost_usd'
                        AND format_type(atttypid, atttypmod) = 'numeric(18,6)') AS costs
                FROM pg_attribute a JOIN pg_class t ON t.oid = a.attrelid
                WHERE t.relnamespace = 'public'::regnamespace AND t.relkind = 'r'
                    AND t.relname <> 'flyway_schema_history' AND a.attnum > 0 AND NOT a.attisdropped
                """);
        assertThat(columns).containsExactlyInAnyOrderEntriesOf(Map.of("generated_ids", 6L, "instants", 24L,
                "wide_ids", 4L, "documents", 6L, "labels", 2L, "costs", 1L));
    }

    static void verifyForeignKeys(JdbcTemplate jdbc) {
        // Pair each child and target column by position, including both legs of the proposal FK.
        var references = jdbc.queryForList("""
                SELECT f.conname || ' ' || child.relname || '(' ||
                    string_agg(a.attname, ',' ORDER BY k.pos) || ') -> ' || parent.relname || '(' ||
                    string_agg(b.attname, ',' ORDER BY k.pos) || ') ' || f.confdeltype::text
                FROM pg_constraint f
                JOIN pg_class child ON child.oid = f.conrelid
                JOIN pg_class parent ON parent.oid = f.confrelid
                JOIN pg_index target ON target.indexrelid = f.conindid AND target.indrelid = parent.oid
                CROSS JOIN LATERAL unnest(f.conkey, f.confkey) WITH ORDINALITY AS k(src, dst, pos)
                JOIN pg_attribute a ON a.attrelid = child.oid AND a.attnum = k.src
                JOIN pg_attribute b ON b.attrelid = parent.oid AND b.attnum = k.dst
                WHERE f.contype = 'f' AND f.convalidated AND target.indisunique AND target.indisvalid
                    AND child.relnamespace = 'public'::regnamespace AND parent.relnamespace = child.relnamespace
                GROUP BY f.oid, f.conname, f.confdeltype, child.relname, parent.relname
                HAVING bool_and(a.attnotnull AND a.atttypid = b.atttypid AND a.atttypid = CASE a.attname
                    WHEN 'issue_number' THEN 'integer'::regtype
                    WHEN 'repository_key' THEN 'text'::regtype
                    ELSE 'uuid'::regtype END)
                """, String.class);
        // PostgreSQL confdeltype codes a = NO ACTION, c = CASCADE.
        assertThat(references).containsExactlyInAnyOrder(
                "fk_model_run model_invocations(run_id) -> triage_runs(id) c",
                "fk_proposal_delivery proposed_actions(job_id,delivery_id) -> triage_jobs(id,delivery_id) a",
                "fk_proposal_repo_issue proposed_actions(delivery_id,repository_key,issue_number) -> webhook_deliveries(id,repository_key,issue_number) a",
                "fk_proposal_run_issue proposed_actions(run_id,issue_number) -> triage_runs(id,issue_number) a",
                "fk_jobs_delivery triage_jobs(delivery_id) -> webhook_deliveries(id) a",
                "fk_runs_job triage_runs(job_id) -> triage_jobs(id) a",
                "fk_invocations_run tool_invocations(run_id) -> triage_runs(id) c",
                "fk_proposals_job proposed_actions(job_id) -> triage_jobs(id) a",
                "fk_proposals_run_job proposed_actions(run_id,job_id) -> triage_runs(id,job_id) a",
                "fk_exec_proposal action_executions(proposal_id) -> proposed_actions(id) a");
    }

    static void verifyIndexes(JdbcTemplate jdbc) {
        var indexes = jdbc.query("""
                SELECT t.relname, i.relname, x.indisunique, owner.contype, owner.conname,
                       (SELECT string_agg(pg_get_indexdef(i.oid, n, false), ',' ORDER BY n)
                        FROM generate_series(1, x.indnkeyatts) n),
                       pg_get_expr(x.indpred, x.indrelid)
                FROM pg_index x JOIN pg_class t ON t.oid = x.indrelid JOIN pg_class i ON i.oid = x.indexrelid
                JOIN pg_am am ON am.oid = i.relam
                LEFT JOIN pg_constraint owner ON owner.conindid = i.oid AND owner.contype IN ('p','u')
                WHERE t.relnamespace = 'public'::regnamespace AND t.relname <> 'flyway_schema_history'
                  AND x.indisvalid AND x.indisready AND am.amname = 'btree' AND 0 = ALL(x.indoption)
                """, (rs, row) -> new Index(rs.getString(1), rs.getString(2), rs.getBoolean(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)));
        assertThat(indexes).extracting(Index::signature).containsExactlyInAnyOrder(
                "webhook_deliveries_pkey webhook_deliveries(id) p",
                "uq_delivery_identity webhook_deliveries(id,repository_key,issue_number) u",
                "uq_job_delivery triage_jobs(id,delivery_id) u",
                "uq_run_issue triage_runs(id,issue_number) u",
                "idx_proposal_history proposed_actions(repository_key,issue_number,job_id) index",
                "uq_pending_issue proposed_actions(repository_key,issue_number) unique",
                "triage_jobs_pkey triage_jobs(id) p",
                "model_invocations_pkey model_invocations(run_id,turn) p",
                "triage_runs_pkey triage_runs(id) p",
                "tool_invocations_pkey tool_invocations(id) p",
                "proposed_actions_pkey proposed_actions(id) p",
                "action_executions_pkey action_executions(id) p",
                "uq_webhook_deliveries_delivery_id webhook_deliveries(delivery_id) u",
                "idx_deliveries_hash webhook_deliveries(payload_hash,received_at) index",
                "uq_active_job triage_jobs(idempotency_key) unique",
                "idx_jobs_due triage_jobs(next_run_at,created_at) index",
                "idx_jobs_leases triage_jobs(locked_until) index",
                "idx_jobs_delivery triage_jobs(delivery_id) index",
                "uq_runs_job_lease triage_runs(job_id,lease_version) u",
                "uq_runs_id_job triage_runs(id,job_id) u",
                "idx_runs_issue triage_runs(issue_number) index",
                "uq_invocations_run_step tool_invocations(run_id,step_index) u",
                "uq_proposals_run proposed_actions(run_id) u",
                "uq_live_proposal proposed_actions(job_id) unique",
                "idx_proposals_job proposed_actions(job_id) index",
                "idx_proposals_status proposed_actions(approval_status,created_at) index",
                "uq_exec_key action_executions(execution_key) u",
                "uq_exec_proposal_action action_executions(proposal_id,action_type) u",
                "idx_exec_due action_executions(next_run_at,created_at) index",
                "idx_exec_leases action_executions(locked_until) index",
                "operational_totals_pkey operational_totals(metric,dimension) p",
                "model_by_reservation model_invocations(reserved_at) index",
                "model_by_settlement model_invocations(settled_at) index",
                "terminal_jobs triage_jobs(terminal_at) index",
                "operational_state_pkey operational_state(instance,signal) p",
                "operational_freshness operational_state(observed_at) index",
                "alert_state_pkey alert_state(condition_name) p",
                "pending_review_age proposed_actions(created_at,id) index",
                "delivery_retention webhook_deliveries(received_at,id) index",
                "run_retention triage_runs(completed_at,id) index",
                "pending_job_age triage_jobs(created_at) index",
                "pending_execution_age action_executions(created_at) index",
                "execution_dead_letters action_executions(id) index");
        for (var index : indexes) {
            switch (index.name) {
                case "uq_active_job" -> index.matches(jdbc, "PENDING", "PROCESSING", "RETRY_WAIT");
                case "idx_jobs_due", "idx_exec_due" -> index.matches(jdbc, "PENDING", "RETRY_WAIT");
                case "idx_jobs_leases", "idx_exec_leases" -> index.matches(jdbc, "PROCESSING");
                case "uq_pending_issue", "pending_review_age" -> index.matches(jdbc, "PENDING_APPROVAL");
                case "pending_job_age", "pending_execution_age" -> index.matches(jdbc, "PENDING");
                case "execution_dead_letters" -> index.matches(jdbc, "DEAD_LETTER");
                case "model_by_reservation", "model_by_settlement", "terminal_jobs" ->
                        assertThat(index.predicate).as(index.name).isEqualTo("(" + index.keys + " IS NOT NULL)");
                case "run_retention" ->
                        assertThat(index.predicate).as(index.name).isEqualTo("(completed_at IS NOT NULL)");
                case "delivery_retention" ->
                        assertThat(index.predicate).as(index.name).isEqualTo("(payload_json <> '{}'::jsonb)");
                case "uq_live_proposal" -> index.matches(jdbc, "PENDING_APPROVAL", "APPROVED");
                default -> assertThat(index.predicate).as(index.name).isNull();
            }
        }
    }

    private record Index(String table, String name, boolean unique, String constraintType, String owner,
                         String keys, String predicate) {
        String signature() {
            String kind = unique ? "unique" : "index";
            if (constraintType != null) {
                assertThat(owner).isEqualTo(name);
                assertThat(unique).as(name).isTrue();
                kind = constraintType;
            }
            return name + " " + table + "(" + keys + ") " + kind;
        }

        void matches(JdbcTemplate jdbc, String... expected) {
            assertThat(predicate).as(name).isNotNull();
            // Evaluate only predicates installed by our migrations in the disposable fixture.
            // Compare membership across the full status vocabulary, independent of deparser formatting.
            String column = table.equals("proposed_actions") ? "approval_status" : "status";
            List<String> included = jdbc.queryForList("""
                    SELECT %s FROM unnest(ARRAY['PENDING','PROCESSING','RETRY_WAIT','SUCCEEDED','SKIPPED',
                        'DEAD_LETTER','PENDING_APPROVAL','APPROVED','REJECTED','SUPERSEDED','STALE',
                        'EXECUTED','EXECUTION_FAILED']::varchar[]) AS states(%s) WHERE %s
                    """.formatted(column, column, predicate), String.class);
            assertThat(included).as(name).containsExactlyInAnyOrder(expected);
        }
    }
}
