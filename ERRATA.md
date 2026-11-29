# V3 Build Guide Errata

Findings are based on static review of the [original PDF](docs/handoffs/GitHub_Issue-Triage_Agent_Build_Guide_v3.pdf). Page references use PDF page numbers. VERIFIED confirms a guide-level conflict or gap. PROPOSED identifies a design risk awaiting implementation evidence. NEEDS_CLARIFICATION records an unresolved choice or missing evidence. NOT_REPRODUCED is available for checks where the reported issue is absent. Correction approval records an authorized design direction. Implementation verification records test evidence separately. Findings without an approval entry retain their existing review status.

## Preliminary issues

### E01 — Process role isolation

- **Affected milestones** — M0, M11
- **Original PDF page and section** — 7 M0 Profiles and Exit gate; 38 M11 Compose stack
- **Original behaviour** — Local launch combines all three profiles while API and worker reject the write credential and executor requires it.
- **Identified problem** — A combined process cannot meet both startup predicates or isolate its environment.
- **Concrete failure scenario** — The executor requires the same token whose presence stops the API context.
- **Severity** — Critical
- **Approved correction direction** — Run exactly one role per process, including locally. Reject combined role activation. Verify credential rejection as each capability is introduced.
- **Required acceptance test** — Start three separate processes with minimal environments and reject combined activation. Verify rejection of a write token in API and worker and enforcement of the executor requirement when write capability is introduced.
- **Guide finding status** — — VERIFIED
- **Correction approval** — APPROVED
- **Implementation verification** — PENDING

### E02 — Role-specific secrets

- **Affected milestones** — M0, M11
- **Original PDF page and section** — 6–7 M0 Typed configuration; 38 M11 Compose stack
- **Original behaviour** — Shared configuration requires webhook and read credentials. The executor environment supplies neither.
- **Identified problem** — Global binding and validation conflict with a minimal executor environment.
- **Concrete failure scenario** — The executor fails validation or receives unrelated privileges to bypass startup failure.
- **Severity** — High
- **Approved correction direction** — Define explicit required and forbidden credential matrices for API, worker and executor. Activate credentials only at the milestone introducing the owning capability.
- **Required acceptance test** — For each role and capability stage, remove or blank required credentials and inject forbidden credentials independently. Verify readable errors that omit credential values.
- **Guide finding status** — — VERIFIED
- **Correction approval** — APPROVED
- **Implementation verification** — PENDING

### E03 — Spring auto-configuration

- **Affected milestones** — M0, M5, M7
- **Original PDF page and section** — 6 M0 Dependencies; 27 M7 Authentication; 38 M11 Compose stack
- **Original behaviour** — The single artifact uses AI and OAuth starters, while application beans have role profiles.
- **Identified problem** — The guide leaves starter activation conditions unspecified. Exact failure depends on the provider and pinned versions.
- **Concrete failure scenario** — The executor may fail when a model starter expects its API key, or worker OAuth configuration may be activated unintentionally.
- **Severity** — High
- **Approved correction direction** — Isolate provider, OAuth and other role-owned auto-configuration. Verify independent startup and bean isolation.
- **Required acceptance test** — Verify independent production-like startup and absence of AI, OAuth and GitHub writer beans wherever forbidden.
- **Guide finding status** — — PROPOSED
- **Correction approval** — APPROVED
- **Implementation verification** — PENDING

### E04 — Development database credentials

- **Affected milestones** — M0
- **Original PDF page and section** — 6 M0 Steps 3 and 5
- **Original behaviour** — The YAML example provides a database password fallback and Compose sets the same example value.
- **Identified problem** — The config fallback contradicts the stated no-secret-default rule.
- **Concrete failure scenario** — An incomplete deployment silently uses the development password.
- **Severity** — High
- **Approved correction direction** — Require explicitly supplied database credentials for the app and Compose. Prohibit password fallbacks and committed secrets.
- **Required acceptance test** — Omit or blank database credentials and assert the application and Compose reject them. Supply credentials through an ignored local environment and verify connection.
- **Guide finding status** — — VERIFIED
- **Correction approval** — APPROVED
- **Implementation verification** — PENDING

### E05 — Dependency compatibility

- **Affected milestones** — M0, M11
- **Original PDF page and section** — 3 Conventions; 5 Prerequisites; 6 M0 Dependencies; 38 M11 GitHub Actions
- **Original behaviour** — The guide specifies Java 21, Boot 3.4.x and Maven 3.9+, and calls for BOMs without exact releases.
- **Identified problem** — The provider starter, plugin, BOM precedence and integration combination are unresolved.
- **Concrete failure scenario** — Importing Spring AI 1.1.x with Boot 3.4.x goes outside its documented Boot line.
- **Severity** — High
- **Approved correction direction** — Adopt Spring Boot 4.2.0 and Spring AI BOM 2.1.0 on Java 21. Validate the effective dependency graph and candidate pins in M0. See [ADR-023](docs/decisions.md#adr-023--exact-dependency-baseline).
- **Required acceptance test** — Verify effective POM, Java 21 clean build, per-role startup, Flyway on PostgreSQL, and WireMock/Testcontainers tests after M0 authorization.
- **Guide finding status** — — NEEDS_CLARIFICATION
- **Correction approval** — APPROVED
- **Implementation verification** — PENDING

### E06 — Retry attempt semantics

- **Affected milestones** — M1, M3, M8
- **Original PDF page and section** — 8 M1 V2 schema; 16–18 M3 Claim, Failure and Reaper; 30 M8 Executor worker
- **Original behaviour** — M1 says failures only; M3 increments on claim, reverses rate limits and counts crashes against the cap.
- **Identified problem** — Failures, claims and total executions are described as the same counter.
- **Concrete failure scenario** — Rate limits allow more than four real claims, and a crash counts before a failure handler runs.
- **Severity** — High
- **Proposed correction** — Define attempt_count as charged attempts: increment atomically on claim, refund once on fenced classified throttling, charge expired claims. Track absolute claims separately through lease_version and bound repeated throttling by policy.
- **Required acceptance test** — Exercise four failures with 10/30/90 backoff, four expiry crashes, and interleaved throttles with monotonic fencing.
- **Decision status** — VERIFIED

### E07 — Webhook idempotency

- **Affected milestones** — M1, M2
- **Original PDF page and section** — 8 M1 V1/V2; 13–14 M2 Transactional enqueue
- **Original behaviour** — Unique delivery ID and active-key partial index use ON CONFLICT. Payload replay uses a pre-insert count. Keys concatenate event fields.
- **Identified problem** — The same ID is protected. Distinct IDs can race the replay read. Key bounds and identity normalization are unspecified.
- **Concrete failure scenario** — Two requests see zero matching hashes. If the first job becomes terminal before the second job insert, both can enqueue. Long input can overflow a bounded column.
- **Severity** — High
- **Proposed correction** — Validate delivery IDs, bound and canonicalize business keys, and serialize the timed replay decision by payload identity or use a transactionally claimed replay record. Preserve legitimate later revisions.
- **Required acceptance test** — Run synchronized requests with same and different delivery IDs, include a terminal-status interleaving and maximum-length inputs, and verify legitimate later revisions.
- **Decision status** — VERIFIED

### E08 — Webhook payload validation

- **Affected milestones** — M2
- **Original PDF page and section** — 13–14 M2 Payload DTOs and Controller
- **Original behaviour** — The controller catches JSON mapping errors and directly reads nested records and primitive issue number.
- **Identified problem** — Syntactically valid but incomplete JSON is accepted by decoding without structural checks.
- **Concrete failure scenario** — An applicable event missing repository or sender throws a null dereference. An omitted number may bind as zero.
- **Severity** — High
- **Proposed correction** — Validate event-specific shape and required fields after signature verification and before persistence. Define 400 for malformed relevant payloads.
- **Required acceptance test** — Cover signed malformed JSON, JSON null, missing nested fields, wrong types and invalid issue numbers. Assert no rows and 400.
- **Decision status** — VERIFIED

### E09 — Lease expiry and fencing

- **Affected milestones** — M3, M8
- **Original PDF page and section** — 16–18 M3 Heartbeat, Completion and Failure; 30–31 M8 Executor and exceptions
- **Original behaviour** — Ownership checks use status and lease_version; the reaper changes status later.
- **Identified problem** — The token remains valid in SQL after time expiry until recovery, contrary to the stated behavior.
- **Concrete failure scenario** — A paused owner resumes before the reaper and extends a timed-out lease or commits a terminal update.
- **Severity** — Critical
- **Proposed correction** — Require live lease, matching token and processing state in every ownership-sensitive mutation, using database time and an explicit equality boundary. Roll back side effects on zero rows.
- **Required acceptance test** — Expire an owner without running the reaper. Its heartbeat, completion and failure all affect zero rows in both queues.
- **Decision status** — VERIFIED

### E10 — Run creation and pre-filtering

- **Affected milestones** — M3–M5
- **Original PDF page and section** — 16 M3 Start a run; 20 M4 Exceptions; 21, 23 M5 Pre-filter and Exceptions
- **Original behaviour** — M3 inserts a run per claim; M5 skips with no run and no cost.
- **Identified problem** — The guide omits the transition to filtering before run insertion.
- **Concrete failure scenario** — A bot issue is skipped after the claim already created a RUNNING row.
- **Severity** — High
- **Proposed correction** — Separate claim from run creation. Fetch and filter first, then create the run under a current-lease guard. Record pre-run failures on the job.
- **Required acceptance test** — Skipped and deleted issues leave no run or cost. An eligible claim creates one run and an expired claim creates none.
- **Decision status** — VERIFIED

### E11 — Reaper atomicity

- **Affected milestones** — M3, M9
- **Original PDF page and section** — 17 M3 Lease reaper; 44 Appendix B
- **Original behaviour** — The guide updates expired jobs and then marks matching runs failed.
- **Identified problem** — One atomic transaction and the match on the recovered lease version are unspecified.
- **Concrete failure scenario** — A crash after job recovery leaves a RUNNING row, or the follow-up races a new claim and updates the wrong run.
- **Severity** — High
- **Proposed correction** — Update jobs and exact matching running runs in one transaction using returned job IDs and prior lease versions.
- **Required acceptance test** — Force rollback between updates and race a reclaim after recovery. Only the expired run is failed.
- **Decision status** — VERIFIED

### E12 — GitHub rate limits

- **Affected milestones** — M4, M8
- **Original PDF page and section** — 19–20 M4 Error mapping; 31 M8 Exceptions
- **Original behaviour** — Only 403/429 with Retry-After or remaining zero are recognized as rate limits.
- **Identified problem** — Headerless secondary throttles, missing or malformed reset and bounded fallback are unspecified.
- **Concrete failure scenario** — Secondary 403 without headers dead-letters as auth failure, or 429 retries with the ordinary short schedule.
- **Severity** — High
- **Proposed correction** — Distinguish throttle from permission 403, honor usable Retry-After/reset, wait at least one minute on identified secondary throttles without guidance, then use bounded increasing backoff. Keep transient I/O and 5xx separate. See [GitHub REST best practices](https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api).
- **Required acceptance test** — Mock primary and secondary cases, malformed headers, permission 403, 5xx and timeouts. Assert classification, delay and attempt charge.
- **Decision status** — VERIFIED

### E13 — Smoke-test credential isolation

- **Affected milestones** — M4, M8
- **Original PDF page and section** — 20 M4 Exit gate; 30–31 M8 Goal and executor boundary
- **Original behaviour** — A single smoke runner performs reads and writes with the write credential explicitly supplied for writes.
- **Identified problem** — The smoke gate can bypass the production process role boundary.
- **Concrete failure scenario** — A local all-purpose runner receives both credentials and posts without traversing the approved execution path.
- **Severity** — High
- **Proposed correction** — Split read smoke from writes. Exercise actual executor via approved test proposals in the sandbox, or amend M4 to use mock writes and defer live writes to M8.
- **Required acceptance test** — Prove the read smoke lacks write credentials and real writes occur only via approved sandbox executor work.
- **Decision status** — VERIFIED

### E14 — Hard agent execution limits

- **Affected milestones** — M5–M6
- **Original PDF page and section** — 5 Prerequisites; 21–23 M5 Hard limits and Tests; 44 Appendix B
- **Original behaviour** — Tool wrappers return a stop message; model-turn counting depends on Spring AI hooks.
- **Identified problem** — Blocking tool dispatch or suggesting termination does not stop further model invocations.
- **Concrete failure scenario** — A stub model ignores the message and keeps requesting tools or making loop turns past the cap.
- **Severity** — Critical
- **Proposed correction** — Own the loop or use a verified hard-stopping framework mechanism. Reserve counts before external calls and enforce deadlines, cancellation and repair budgets in application code.
- **Required acceptance test** — A non-cooperative stub never receives a seventh model turn or dispatches an eleventh tool; zero further calls occur after deadline or lease-loss detection.
- **Decision status** — VERIFIED

### E15 — LLM cost ceiling

- **Affected milestones** — M5, M6, M10
- **Original PDF page and section** — 22–23 M5 Budget enforcement and Exit gate; 25–26 M6 Repair; 37 M10 Exceptions
- **Original behaviour** — Input size is estimated before a call; spending above the ceiling is recorded after it.
- **Identified problem** — A completed invocation may already exceed available budget.
- **Concrete failure scenario** — A repair turn with expanded tool history consumes more than the remaining allowance before BUDGET is set.
- **Severity** — High
- **Proposed correction** — Pre-reserve conservative priced input and capped output per invocation, including repair. Reconcile actual usage and treat missing telemetry as reserved spend. Provider tokenization, billing categories, internal retries and final invoicing can differ; the application estimate cannot guarantee billed totals.
- **Required acceptance test** — Assert an unaffordable call never leaves the application, reservations are cumulative, and missing or higher-than-expected usage stops further spending.
- **Decision status** — VERIFIED

### E16 — Deterministic snapshot hashing

- **Affected milestones** — M5, M7, M8
- **Original PDF page and section** — 21 M5 Fresh snapshot; 27 M7 Approval; 31 M8 Staleness check
- **Original behaviour** — The triage hash concatenates fields with sorted labels. The execution hash excludes labels.
- **Identified problem** — No field framing, encoding, null policy or canonical comparator is specified.
- **Concrete failure scenario** — A title/body boundary change preserves the concatenated preimage even though the issue changed.
- **Severity** — High
- **Proposed correction** — Use versioned canonical UTF-8 structured serialization with explicit null handling, stable label sorting and separate review/content hash domains.
- **Required acceptance test** — Reordered labels hash equally, distinct field partitions differ, and label-only changes affect only the review hash. Test Unicode and nulls.
- **Decision status** — VERIFIED

### E17 — Concurrent proposal staging

- **Affected milestones** — M1, M2, M6
- **Original PDF page and section** — 10 M1 Live index; 14 M2 Coalescing; 26 M6 Staging
- **Original behaviour** — Partial uniqueness is per job, but staging supersedes pending proposals by issue without comparing run order.
- **Identified problem** — The index neither enforces issue-wide uniqueness nor identifies the newest event.
- **Concrete failure scenario** — An older delayed job marks a newer proposal superseded, or two concurrent first proposals both become pending.
- **Severity** — High
- **Proposed correction** — Serialize staging per repository and issue, compare a persisted monotonic ordering key, and define how pending proposals coexist with already approved work.
- **Required acceptance test** — Stage two jobs in inverse completion order and simultaneously. The newest eligible pending proposal wins, and approved work follows the approved policy.
- **Decision status** — VERIFIED

### E18 — Repository archive extraction

- **Affected milestones** — M6
- **Original PDF page and section** — 24 M6 Code search, local checkout
- **Original behaviour** — Archive extraction is requested; traversal checks apply to search paths and file size filters apply to search results.
- **Identified problem** — The write phase lacks containment, entry type and resource bounds.
- **Concrete failure scenario** — An unsafe archive entry or link escapes the extraction directory, or an oversized archive exhausts disk before search.
- **Severity** — High
- **Proposed correction** — Use a vetted safe extraction path. Reject unsafe names and link/device entries, enforce compressed/expanded/entry limits, validate real-path containment, and publish only complete checkouts.
- **Required acceptance test** — With synthetic archives, assert unsafe entries and size overages are refused, no writes escape, and the previous checkout stays usable.
- **Decision status** — VERIFIED

### E19 — Draft sanitization

- **Affected milestones** — M6, M7, M10
- **Original PDF page and section** — 25 M6 Draft sanitiser; 27–28 M7 Review and Approval; 36 M10 Metrics
- **Original behaviour** — Regex strips some syntax and wraps matched mentions. UI re-sanitizes edited content.
- **Identified problem** — The displayed mention class excludes ordinary preceding spaces. Regex coverage for rendered link/image constructs is incomplete.
- **Concrete failure scenario** — A normal mention following a space survives. Reference-style Markdown may render an image despite inline-image removal.
- **Severity** — High
- **Proposed correction** — Define a shared render-aware Markdown policy, normalize before applying it, and verify the final output at staging, approval and before posting.
- **Required acceptance test** — Cover mentions at word boundaries, existing code spans, reference links/images, entities, unsafe destinations and repeat sanitization using benign fixtures.
- **Decision status** — VERIFIED

### E20 — Repair attempt policy

- **Affected milestones** — M6
- **Original PDF page and section** — 25–26 M6 Repair, fallback and Tests
- **Original behaviour** — The sequence allows one repair after the initial call; tests say fallback on the third attempt.
- **Identified problem** — The acceptance text can imply a third model call.
- **Concrete failure scenario** — An implementation adds a second repair and exceeds the two-invocation policy.
- **Severity** — Medium
- **Proposed correction** — Specify at most two invocations, including initial plus optional repair. Fallback after repair failure or insufficient budget.
- **Required acceptance test** — Assert two calls on repeated malformed output, one when repair is disallowed, and no third call.
- **Decision status** — VERIFIED

### E21 — OAuth identity and stale confirmation

- **Affected milestones** — M7
- **Original PDF page and section** — 27–29 M7 Authentication, Approval and Tests
- **Original behaviour** — Authorization uses GitHub logins; audit uses Authentication.getName(); stale review uses a boolean.
- **Identified problem** — Stable IDs are unspecified and the boolean lacks a binding to what was actually reviewed.
- **Concrete failure scenario** — A renamed login breaks or misattributes authorization. A subsequent issue edit is accepted by reusing the stale confirmation.
- **Severity** — High
- **Proposed correction** — Allow-list GitHub immutable user IDs, audit both stable ID and display login, and bind confirmation to reviewed snapshot hash, proposal revision, reviewer and expiry.
- **Required acceptance test** — Exercise rename, mismatched principal, and edits between stale display and confirm. Require fresh confirmation for a changed snapshot.
- **Decision status** — VERIFIED

### E22 — Approved content integrity

- **Affected milestones** — M7–M8
- **Original PDF page and section** — 28 M7 Frozen payload; 30–31 M8 Handlers and Staleness
- **Original behaviour** — Approval duplicates frozen actions in final fields and payload JSON. approvedContentHash describes issue content.
- **Identified problem** — There is no cryptographic binding to the approved action payload, revision and target.
- **Concrete failure scenario** — An accidental or unauthorized payload update changes the outgoing comment without changing the issue hash.
- **Severity** — High
- **Proposed correction** — Use a canonical approved action manifest and verify it before dispatch. Protect the integrity value independently with restricted writes or an API-held signing key if malicious database changes are in scope. Specify deterministic marker handling and permitted label removals.
- **Required acceptance test** — Tamper with target, revision, labels and comment independently. Each fails closed before an outgoing write.
- **Decision status** — VERIFIED

### E23 — Stale execution retries

- **Affected milestones** — M8
- **Original PDF page and section** — 31 M8 Staleness check and Rolling up status
- **Original behaviour** — Stale actions dead-letter and need review. Generic manual retry matches any DEAD_LETTER.
- **Identified problem** — The retry SQL allows stale executions to reset without fresh approval.
- **Concrete failure scenario** — An old stale action is requeued and later runs if issue content returns to the original hash.
- **Severity** — High
- **Proposed correction** — Require fresh approval for stale work and disallow ordinary retry of stale actions. Revalidate on every write attempt.
- **Required acceptance test** — Retry stale actions directly and concurrently and after content reversion. Require a new approval and execution identity.
- **Decision status** — VERIFIED

### E24 — Concurrent execution aggregation

- **Affected milestones** — M8
- **Original PDF page and section** — 31 M8 Rolling up status
- **Original behaviour** — Each action update recalculates proposal status in the same transaction.
- **Identified problem** — Independent action rows can be updated concurrently and each worker can aggregate from an incomplete snapshot.
- **Concrete failure scenario** — Both actions commit SUCCEEDED, but the parent remains APPROVED.
- **Severity** — High
- **Proposed correction** — Serialize child mutation and rollup per proposal with one parent lock order. Define STALE precedence and manual retry interaction.
- **Required acceptance test** — Complete parallel actions and race stale/failure/retry transitions at production isolation. Parent always reflects committed children.
- **Decision status** — VERIFIED

### E25 — External side-effect fencing

- **Affected milestones** — M8, M11
- **Original PDF page and section** — 30–31 M8 Post comment and Exceptions; 39 M11 Chaos
- **Original behaviour** — A marker check precedes POST, with a short retry delay and acknowledged listing lag.
- **Identified problem** — Database ownership cannot make the external marker-check/POST atomic or cancel an in-flight write.
- **Concrete failure scenario** — An expired request succeeds remotely after a newer owner's marker search, producing two comments.
- **Severity** — Critical
- **Proposed correction** — Recheck lease and approval immediately before dispatch, bound requests, reconcile ambiguous outcomes by stable marker and author, and escalate unresolved ambiguity after a bounded reconciliation window. Record residual duplicates and partial outcomes.
- **Required acceptance test** — Simulate lost response, delayed visibility, finite pagination and an outstanding POST overlapping lease recovery. Confirm no blind repost after ambiguity and surface unresolved outcomes.
- **Decision status** — VERIFIED

### E26 — Reconciler consistency

- **Affected milestones** — M1, M9
- **Original PDF page and section** — 8 M1 Delivery schema; 33–34 M9 Reconciler and Tests
- **Original behaviour** — Synthetic event IDs include repo/time. The acceptance case simulates a missed event by deleting a delivery.
- **Identified problem** — The example ID may exceed 64 characters and a referenced delivery cannot be deleted. Issue identity lives on the delivery/run, not the job row directly.
- **Concrete failure scenario** — A long repo causes insert failure, or deleting a delivery with a job violates its foreign key.
- **Severity** — High
- **Proposed correction** — Use bounded deterministic synthetic identity, canonical issue lookup through delivery/job relations, a common enqueue contract, and a fixture that omits both rows.
- **Required acceptance test** — Start with an issue absent from both tables and reconcile concurrently. Assert one valid row pair; existing skipped work remains skipped.
- **Decision status** — VERIFIED

### E27 — Prompt replay determinism

- **Affected milestones** — M5, M10
- **Original PDF page and section** — 21 M5 Prompt builder; 35 M10 Replay
- **Original behaviour** — A random delimiter is injected per request; replay looks up a prompt hash.
- **Identified problem** — Identical logical inputs produce different wire hashes.
- **Concrete failure scenario** — A fresh JVM cannot find its recorded model response for an unchanged case.
- **Severity** — High
- **Proposed correction** — Version and hash a canonical replay representation that normalizes only application-generated boundaries, or inject a deterministic boundary generator in replay. Preserve random production delimiters.
- **Required acceptance test** — Record and replay across processes with different production random seeds. Actual template, tool and input changes invalidate the key.
- **Decision status** — VERIFIED

### E28 — Evaluation consistency

- **Affected milestones** — M6, M10
- **Original PDF page and section** — 25–26 M6 Draft sanitiser and adversarial tests; 36 M10 Metrics
- **Original behaviour** — Sanitization permits repo links, while injection evaluation says no live links.
- **Identified problem** — The permitted behavior and scoring policy differ unless the evaluation rule is scoped precisely.
- **Concrete failure scenario** — A correctly grounded same-repo link is accepted by sanitizer and rejected by the metric.
- **Severity** — Medium
- **Proposed correction** — Decide whether repo links are permitted in adversarial drafts, and use explicit shared assertions for allowed destinations, forbidden live links and inert mentions.
- **Required acceptance test** — Evaluate both an allowed repo link and forbidden external destinations against the same staging, approval and benchmark policy.
- **Decision status** — VERIFIED

### E29 — Secret file exclusions

- **Affected milestones** — M0, M11
- **Original PDF page and section** — 7 M0 Step 7; 38 M11 Compose stack
- **Original behaviour** — M0 adds .env to ignore while M11 uses three suffixed env files.
- **Identified problem** — The prescribed exact rule alone does not cover the role files.
- **Concrete failure scenario** — A developer stages a role file containing credential values.
- **Severity** — High
- **Proposed correction** — Ignore role and local secret filenames, explicitly permit sanitized examples, and use pre-commit/CI secret scanning only if authorized. Ignore rules do not protect tracked or force-added files.
- **Required acceptance test** — git check-ignore must match role files and representative secret paths while sanitized examples and wrapper files remain eligible.
- **Decision status** — VERIFIED
- **M0 review** — Prior PRE-M0 ignore checks passed for representative role and secret paths, sanitized examples and Wrapper files. Recheck actual filenames in M0. Existing evidence leaves no open M0 design decision for this finding. Secret scanning remains an unapproved proposal.

### E30 — Optional embedding implementation

- **Affected milestones** — M12
- **Original PDF page and section** — 40–41 M12 Schema, Embedding service, Query and Exceptions
- **Original behaviour** — The query returns metadata and score but promises snippets. Schema stores neither body nor snippet. HNSW is created in schema and advised after backfill.
- **Identified problem** — Snippet provenance, stable tie-breaking and index rollout are unspecified.
- **Concrete failure scenario** — The response lacks the requested text or performs extra unbounded network reads; unchanged embedding hash may leave metadata stale.
- **Severity** — Medium
- **Proposed correction** — Choose bounded stored snippets or verified bounded fetches, refresh metadata independently of embedding changes, define model/dimension migration and HNSW rollout, and add deterministic tie-breaking.
- **Required acceptance test** — Verify snippet provenance and limits, metadata-only updates, stable equal-score order, model mismatch rejection and keyword fallback.
- **Decision status** — VERIFIED

## Additional findings

### E31 — Compose health dependency

- **Affected milestones** — M0, M11
- **Original PDF page and section** — 7 M0 Exceptions; 38 M11 Dockerfile and Compose stack
- **Original behaviour** — The M0 DB-only Compose references depends_on expectations; M11 waits on API service health and introduces a Dockerfile healthcheck.
- **Identified problem** — The M0 host-run JVM is outside the Compose dependency graph. M11’s health check details must match the API management endpoint and readiness.
- **Concrete failure scenario** — Starting the M0 JVM before PostgreSQL is healthy can fail before Compose could order anything.
- **Severity** — Medium
- **Approved M0 correction direction** — Confirm host-side PostgreSQL readiness before API startup. Only the API runs Flyway. Require a usable migrated schema before worker or executor processing. Bound startup waits and report clear failures without credential values.
- **Required acceptance test** — Cold-start development DB and the eventual three-service stack; verify roles wait for usable schema.
- **Guide finding status** — VERIFIED
- **M0 correction approval** — APPROVED
- **Implementation verification** — PENDING
- **M11 review** — The API health contract and full-stack readiness remain open.

### E32 — API approval and execution hash contract

- **Affected milestones** — M7, M8
- **Original PDF page and section** — 27–28 M7 Approval; 31 M8 Staleness check
- **Original behaviour** — M7’s enqueue example passes labels/comment; M8 says each payload stores approvedContentHash.
- **Identified problem** — The handoff omits how to populate and validate the M8 mandatory field.
- **Concrete failure scenario** — An executor gets an approved row with no content hash and cannot verify its staleness safely.
- **Severity** — High
- **Proposed correction** — Make the observed content hash a required immutable part of approval enqueue, with an explicit fail-closed legacy policy.
- **Required acceptance test** — Enqueue both action types and verify the same correct content hash; missing or unknown version never dispatches.
- **Decision status** — VERIFIED

### E33 — Per-run framework version audit

- **Affected milestones** — M1, M5, M9
- **Original PDF page and section** — 9 M1 V3 schema; 22 M5 Call model; 44 Appendix B
- **Original behaviour** — Schema and writes capture model and prompt version. Appendix B also requires Spring Boot and Spring AI versions per run.
- **Identified problem** — No schema or immutable build provenance mapping carries the framework versions.
- **Concrete failure scenario** — A historical run cannot be tied to the exact framework versions used before deployment upgraded.
- **Severity** — Medium
- **Proposed correction** — Persist immutable build provenance per run or a referenced release record resolving both framework versions.
- **Required acceptance test** — Runs across different deployed versions resolve the actual Boot and AI versions after a rolling deployment.
- **Decision status** — VERIFIED
