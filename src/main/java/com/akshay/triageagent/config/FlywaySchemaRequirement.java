package com.akshay.triageagent.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

final class FlywaySchemaRequirement implements SchemaRequirement {
    // Deliberate release boundary. Update both the history and table contracts for future releases.
    private static final List<Migration> REQUIRED = List.of(
            new Migration("1", "V1__webhook_deliveries.sql"),
            new Migration("2", "V2__triage_jobs.sql"),
            new Migration("3", "V3__triage_runs.sql"),
            new Migration("4", "V4__tool_invocations.sql"),
            new Migration("5", "V5__proposed_actions.sql"),
            new Migration("6", "V6__action_executions.sql"),
            new Migration("7", "V7__model_invocations.sql"),
            new Migration("8", "V8__accounting_integrity.sql"),
            new Migration("9", "V9__issue_proposal_staging.sql"),
            new Migration("10", "V10__event_order_immutability.sql"),
            new Migration("11", "V11__operational_accounting.sql"),
            new Migration("12", "V12__operations_state.sql"));

    private static final int REQUIRED_TABLES = 10;

    // Check Flyway 12.11's PostgreSQL column types before reading even an empty history.
    private static final String HISTORY_SHAPE = """
            SELECT c.relkind = 'r' AND NOT c.relrowsecurity AND
                (SELECT count(*) FROM pg_catalog.pg_attribute a
                 WHERE a.attrelid = c.oid AND NOT a.attisdropped
                   AND (a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod), a.attnotnull) IN (
                       ('installed_rank', 'integer', true), ('version', 'character varying(50)', false),
                       ('description', 'character varying(200)', true), ('type', 'character varying(20)', true),
                       ('script', 'character varying(1000)', true), ('checksum', 'integer', false),
                       ('installed_by', 'character varying(100)', true),
                       ('installed_on', 'timestamp without time zone', true),
                       ('execution_time', 'integer', true), ('success', 'boolean', true))) = 10
            FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relname = 'flyway_schema_history'
            """;

    private static final String HISTORY = """
            SELECT installed_rank, version, type, script, success
            FROM ONLY public.flyway_schema_history ORDER BY installed_rank
            """;

    private static final String TABLES = """
            SELECT count(*) FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relkind = 'r'
              AND c.relname IN ('webhook_deliveries', 'triage_jobs', 'triage_runs', 'tool_invocations',
                                'proposed_actions', 'action_executions', 'model_invocations','operational_totals','operational_state','alert_state')
            """;

    @Override
    public State inspect(Connection connection) throws SQLException {
        // The probe owns this fresh connection. Statements inherit its finite pgJDBC queryTimeout.
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
            try (var shape = statement.executeQuery(HISTORY_SHAPE)) {
                if (!shape.next()) {
                    return State.INCOMPLETE;
                }
                if (!shape.getBoolean(1)) {
                    return State.FAILED;
                }
            }
            State history = inspectHistory(statement);
            if (history != State.READY) {
                return history;
            }
            try (var tables = statement.executeQuery(TABLES)) {
                return tables.next() && tables.getInt(1) == REQUIRED_TABLES ? State.READY : State.FAILED;
            }
        } finally {
            connection.rollback();
        }
    }

    private static State inspectHistory(Statement statement) throws SQLException {
        // At most one schema-creation marker, the release set and one row to detect overflow.
        var entries = new ArrayList<Entry>();
        try (var rows = statement.executeQuery(HISTORY + " LIMIT " + (REQUIRED.size() + 2))) {
            while (rows.next()) {
                entries.add(new Entry(rows.getInt("installed_rank"), rows.getString("version"),
                        rows.getString("type"), rows.getString("script"), rows.getBoolean("success")));
            }
        }
        return classify(entries);
    }

    static State classify(List<Entry> entries) {
        int matched = 0;
        int previousRank = -1;
        for (Entry entry : entries) {
            if (!entry.success || entry.rank <= previousRank) {
                return State.FAILED;
            }
            previousRank = entry.rank;
            if (entry.rank == 0 && entry.version == null && "SCHEMA".equals(entry.type)) {
                continue;
            }
            if (entry.rank == 0 || !"SQL".equals(entry.type) || matched == REQUIRED.size()
                    || !REQUIRED.get(matched).equals(new Migration(entry.version, entry.script))) {
                return State.FAILED;
            }
            matched++;
        }
        return matched == REQUIRED.size() ? State.READY : State.INCOMPLETE;
    }

    private record Migration(String version, String script) {}

    record Entry(int rank, String version, String type, String script, boolean success) {}
}
