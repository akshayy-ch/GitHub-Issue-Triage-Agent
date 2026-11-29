# Project progress

The GitHub Issue-Triage Agent ingests and deduplicates signed webhooks, queues work in PostgreSQL, and uses a read-only agent to propose triage. A reviewer approves changes and a separate executor performs recoverable GitHub writes.

**Current milestone** — M0 (M0.2 only)  
**Status** — IN_PROGRESS  
**Acceptance gate** — The technical lead accepted PRE-M0 planning and M0.1. The developer authorized M0.2. M0.2 technical review and M0 runtime acceptance remain pending. [M0.1 handoff](handoffs/M0.1.md) · [M0.2 handoff](handoffs/M0.2.md)

## PRE-M0 checklist

- [x] Inspect repository, existing staged work, Java, Maven, Docker and the guide location.
- [x] Extract all 46 guide pages, record layout limitations and verify the original PDF checksum.
- [x] Create repository governance and verify ignore rules.
- [x] Investigate E01–E30 against the PDF and record additional findings.
- [x] Record architectural choices, dependency evidence and unresolved decisions.
- [x] Verify PRE-M0 changes and deliver the handoff.
- [x] Record the environment recheck, public dependency recommendation and Gemini compatibility. [Compatibility handoff](handoffs/PRE-M0-COMPATIBILITY.md)
- [x] Finalize the recorded technical baseline and E01–E05 correction directions. Review E29 and E31 for M0.
- [x] Obtain technical lead acceptance of PRE-M0 planning and governance.
- [x] Record explicit developer authorization for M0.1.

## Implementation milestones

Guide dependencies come from [the roadmap](build-guide.md#pdf-page-4). Each milestone also requires explicit authorization. Handoff links will be added when those files exist.

| Milestone | Original V3 title | Dependencies | Status | Acceptance gate | Handoff |
| --- | --- | --- | --- | --- | --- |
| M0 | [Skeleton and Local Environment](build-guide.md#pdf-page-6) | M0.1 accepted and M0.2 authorized | IN_PROGRESS | M0.2 technical review and later M0 runtime verification pending | [M0.2](handoffs/M0.2.md) |
| M1 | [Database and Migrations](build-guide.md#pdf-page-8) | M0 | NOT_STARTED | Pending | Pending |
| M2 | [Webhook Ingestion](build-guide.md#pdf-page-12) | M1 | NOT_STARTED | Pending | Pending |
| M3 | [Queue Worker: Claim, Lease, Heartbeat, Fencing, Retry](build-guide.md#pdf-page-16) | M2 | NOT_STARTED | Pending | Pending |
| M4 | [GitHub API Client](build-guide.md#pdf-page-19) | M0 | NOT_STARTED | Pending | Pending |
| M5 | [Pre-Filter and the First Agent (One Read Tool)](build-guide.md#pdf-page-21) | M3, M4 | NOT_STARTED | Pending | Pending |
| M6 | [Full Agent: Code Search, Evidence, Validation, Repair, Staging](build-guide.md#pdf-page-24) | M5 | NOT_STARTED | Pending | Pending |
| M7 | [Approval and Authentication](build-guide.md#pdf-page-27) | M6 | NOT_STARTED | Pending | Pending |
| M8 | [Action Execution: Recoverable GitHub Writes](build-guide.md#pdf-page-30) | M7 | NOT_STARTED | Pending | Pending |
| M9 | [Observability and Operations](build-guide.md#pdf-page-33) | M3 | NOT_STARTED | Pending | Pending |
| M10 | [Evaluation Suite](build-guide.md#pdf-page-35) | M6 | NOT_STARTED | Pending | Pending |
| M11 | [Docker, CI and Chaos Testing](build-guide.md#pdf-page-38) | M0–M10 (roadmap says all) | NOT_STARTED | Pending | Pending |
| M12 (Optional) | [Semantic Duplicate Search with pgvector](build-guide.md#pdf-page-40) | M10 and evidence that keyword recall misses the target | NOT_STARTED | Pending | Pending |

## Outstanding decisions and acceptance gates

- E31 readiness and capability-stage credential ownership are recorded in ADR-027. Their runtime implementation and verification are pending. E29 has existing ignore-rule evidence and requires a check against the actual M0 filenames.
- In authorized M0, verify the Java 21 Wrapper, effective dependency and plugin graph, supporting candidate pins and provider starter resolution. Verify independent startup, role and credential rejection, bean isolation, explicit database credentials, API-only Flyway migrations on real PostgreSQL, cold-start readiness and a WireMock exchange.
- The developer runs Compose and the full Testcontainers verification in IntelliJ. Codex initializes Java 21 per Maven call. Record actual results before accepting M0.
- At the authorized provider milestone, verify exact Gemini runtime integration with mocked LLM responses in automated tests. Any separately authorized live free-tier check uses synthetic data only. Paid inference requires explicit authorization.
- The scaffold was reviewed in M0.1. The preserved Spring context test is scheduled for M0.6 with developer-side infrastructure.
- M0.1 verified the Java 21 Wrapper, effective POM, dependency tree, main compilation and test compilation. PostgreSQL server and Gemini runtime verification remain pending.
- M0.2 compiled main and test sources under Java 21 and passed all 22 selected configuration tests. M0.2 is ready for technical review. Full application startup and integration verification remain pending.
