# Architecture decision register

A guide baseline records the reference design. A guide recommendation or option records a guide choice still open for review. Developer-confirmed and developer-governance entries derive from the PRE-M0 instructions. Proposed changes and exact dependency pins require developer authorization. See [Errata](../ERRATA.md).

## ADR-001 — Java 21 LTS

- **Status** — DEVELOPER_CONFIRMED
- **Affected milestones** — PRE-M0, M0–M12
- **Context** — The guide specifies Java 21 and the developer installed Temurin 21.
- **Decision** — Target Java 21 and use a verified Temurin 21 for builds and CI.
- **Rationale** — Aligns local and CI compilation with the guide.
- **Alternatives** — Use the shell-default Java 25.
- **Consequences** — M0 verification must explicitly resolve Java 21. The detected installation is 21.0.13.1.

## ADR-002 — Spring Boot

- **Status** — SELECTED
- **Affected milestones** — M0–M12
- **Decision** — Use Spring Boot 4.2.0. Adapt modular starters, testing, Jackson 3 and auto-configuration while preserving V3 architecture and business requirements. [Boot 4.2.0 release](https://spring.io/blog/2026/11/19/spring-boot-4-2-0-available-now/) · [Spring projects](https://spring.io/projects/)

## ADR-003 — Spring AI

- **Status** — SELECTED
- **Affected milestones** — M0, M5–M6, M10, M12
- **Decision** — Import Spring AI BOM 2.1.0. Adapt provider configuration, message handling and tool-calling APIs while preserving application hard limits and role boundaries. [Spring AI 2.1.0 release](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)

## ADR-004 — Maven Wrapper

- **Status** — DEVELOPER_CONFIRMED
- **Affected milestones** — M0, M11
- **Context** — Global Maven is intentionally absent. The repository already contains staged Wrapper files.
- **Decision** — Use Maven Wrapper 3.3.4 as the project build entry point and review existing staged files under M0.
- **Rationale** — Reproducible Maven distribution across Windows and CI.
- **Alternatives** — Global Maven installation.
- **Consequences** — Wrapper version, distribution and integrity checks need M0 validation.

## ADR-005 — PostgreSQL 16

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M0–M12
- **Context** — The guide examples use a PostgreSQL 16 pgvector image.
- **Decision** — Use PostgreSQL 16 as the authoritative persistent store.
- **Rationale** — One transactional store for data and queues.
- **Alternatives** — Introduce another data or queue store.
- **Consequences** — Pin a minor release for reproducibility. Review the base image and optional pgvector packaging.

## ADR-006 — JdbcClient or JdbcTemplate

- **Status** — GUIDE_OPTION / PROPOSED
- **Affected milestones** — M1–M3, M7–M9
- **Context** — The queue requires explicit SQL and V3 examples use the JdbcClient fluent style.
- **Decision** — Prefer JdbcClient and use JdbcTemplate when it offers a concrete benefit.
- **Rationale** — Keeps transaction and lock behavior visible.
- **Alternatives** — Use JdbcTemplate throughout or add ORM mapping.
- **Consequences** — Explicit SQL requires integration coverage.

## ADR-007 — Flyway

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M0–M1, M11–M12
- **Context** — V3 requires append-only schema evolution.
- **Decision** — Use Flyway and enable migrations in the API role only.
- **Rationale** — Single migration owner and audited schema evolution.
- **Alternatives** — Manual schema changes or multiple migration owners.
- **Consequences** — Other roles need schema readiness before processing.

## ADR-008 — PostgreSQL-backed durable job queue

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M1–M3, M6, M8–M9
- **Context** — V3 uses a queue table, atomic claims and leases.
- **Decision** — Use PostgreSQL queues for triage and execution with reviewed retry and fencing rules.
- **Rationale** — Enqueue can share a transaction with domain updates.
- **Alternatives** — External broker.
- **Consequences** — Requires explicit concurrency, recovery and retention tests.

## ADR-009 — Modular monolith

- **Status** — DEVELOPER_GOVERNANCE
- **Affected milestones** — M0–M12
- **Context** — V3 uses one artifact and the developer requires a modular monolith preference.
- **Decision** — Keep one artifact with internal module boundaries and separate role processes.
- **Rationale** — Preserves deployment and code simplicity with runtime privilege isolation.
- **Alternatives** — Separate network services or a combined runtime.
- **Consequences** — Shared packaging requires strict bean activation and process-specific wiring.

## ADR-010 — Independent API, worker and executor processes

- **Status** — DEVELOPER_GOVERNANCE / CORRECTION_DIRECTION_APPROVED
- **Affected milestones** — M0, M4–M5, M7–M8, M11
- **Context** — V3 deployment separates roles but permits a conflicting local combined profile.
- **Decision** — Keep one role per process. Review the local launch and required/forbidden credential matrix in E01–E03 and E13.
- **Rationale** — Keeps write, OAuth and model credentials within their authorized boundaries.
- **Alternatives** — Combined local execution or separately built artifacts.
- **Consequences** — Three local contexts and per-role environment setup require M0 verification.

## ADR-011 — Thymeleaf approval interface

- **Status** — GUIDE_RECOMMENDATION
- **Affected milestones** — M7
- **Context** — V3 recommends server-rendered review pages.
- **Decision** — Retain Thymeleaf as the proposed approval UI baseline.
- **Rationale** — Works with server-side validation and Spring Security forms.
- **Alternatives** — Separate frontend or JSON-only approval API.
- **Consequences** — Review templates need escaping, CSRF and conflict handling tests.

## ADR-012 — GitHub OAuth

- **Status** — GUIDE_BASELINE / IDENTITY_PROPOSED
- **Affected milestones** — M7
- **Context** — Reviewers log in through GitHub OAuth. V3 uses a login allow-list.
- **Decision** — Use GitHub OAuth for authentication. Review immutable GitHub user IDs and snapshot-bound confirmation under E21.
- **Rationale** — Separates identity verification from authorization and makes audits stable.
- **Alternatives** — Login-name-only allow-list or a repository-collaborator API authorization check.
- **Consequences** — Deploy an OAuth registration at the authorized milestone and define revocation and session behavior.

## ADR-013 — Single-agent architecture

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M5–M6, M10
- **Context** — V3 explicitly defers multi-agent orchestration.
- **Decision** — Use a single triage agent with read-only tools.
- **Rationale** — Localizes budgets, evidence collection and validation.
- **Alternatives** — Multiple agents or purely deterministic classification.
- **Consequences** — All GitHub write operations remain in the reviewed execution workflow.

## ADR-014 — Application-controlled agent execution limits

- **Status** — TECHNICAL_LEAD_PROPOSAL
- **Affected milestones** — M5–M6, M10
- **Context** — V3 suggests a soft tool stop response but calls for hard caps.
- **Decision** — Enforce turn, tool, deadline and cost reservations before invocation or dispatch. Reconcile usage afterward.
- **Rationale** — Application gates work even when the model ignores instruction text.
- **Alternatives** — Provider- or framework-controlled loop with a proven hard stop.
- **Consequences** — Requires version-specific hooks and tests with a non-cooperative stub. Billing estimates remain provider-dependent.

## ADR-015 — Human-in-the-loop approval

- **Status** — DEVELOPER_GOVERNANCE / GUIDE_BASELINE
- **Affected milestones** — M6–M8
- **Context** — V3 requires a reviewer before executing writes.
- **Decision** — Keep explicit human approval and atomically enqueue approved work.
- **Rationale** — Maintainers own externally visible changes.
- **Alternatives** — Automatic execution or synchronous writes by the UI.
- **Consequences** — Review content binding, stale approval and retry policies before implementing M7–M8.

## ADR-016 — Docker Compose

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M0, M11
- **Context** — V3 uses a local DB service first and a full stack later.
- **Decision** — Use Compose at authorized milestones and preserve role-specific environments.
- **Rationale** — Repeatable development and deployment topology.
- **Alternatives** — Host-installed DB or orchestration platform.
- **Consequences** — The developer runs Docker-dependent verification in IntelliJ. Codex cannot discover the Docker executable.

## ADR-017 — JUnit 5

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M0–M12
- **Context** — V3 calls for Spring Boot Test and JUnit-based evaluation.
- **Decision** — Use JUnit Jupiter with Boot-managed test versions.
- **Rationale** — Keeps test lifecycle aligned with the Spring stack.
- **Alternatives** — Other Java test runners.
- **Consequences** — Verification must include actual test commands and outcomes.

## ADR-018 — Testcontainers

- **Status** — GUIDE_BASELINE / VERSION_PROPOSED
- **Affected milestones** — M0–M3, M7–M12
- **Context** — V3 requires integration tests on real PostgreSQL.
- **Decision** — Use the selected Boot BOM’s Testcontainers version unless an override is approved.
- **Rationale** — Exercises transactional and PostgreSQL-specific behavior.
- **Alternatives** — Mock persistence or H2.
- **Consequences** — Requires Docker and compatible daemon API. Verify container startup in M0.

## ADR-019 — WireMock

- **Status** — GUIDE_BASELINE / VERSION_PROPOSED
- **Affected milestones** — M0, M4, M8, M11
- **Context** — V3 simulates GitHub and model API outcomes.
- **Decision** — Use test-scope WireMock standalone candidate below.
- **Rationale** — Shaded distribution reduces shared server dependency conflicts.
- **Alternatives** — Regular WireMock artifact or in-process client stubs.
- **Consequences** — Validate a stub request and dependency resolution on the final POM.

## ADR-020 — Single target repository

- **Status** — GUIDE_RECOMMENDATION
- **Affected milestones** — M0, M2, M4, M6–M8
- **Context** — V3 MVP scopes configuration and queries to one target.
- **Decision** — Retain one configured target per deployment.
- **Rationale** — Makes routing and GitHub permissions auditable.
- **Alternatives** — Multi-repository onboarding.
- **Consequences** — Verify mismatched repository inputs are rejected or ignored by policy.

## ADR-021 — Separate GitHub sandbox repository

- **Status** — GUIDE_BASELINE
- **Affected milestones** — M2, M4–M8, M11
- **Context** — V3 asks for a private throwaway repository for live tests.
- **Decision** — Use a separate sandbox repository for authorized live tests.
- **Rationale** — Contains deliberate bad cases and test writes.
- **Alternatives** — Use a production project for smoke tests.
- **Consequences** — Sandbox provisioning and credentials are milestone work. No live testing was done in PRE-M0.

## ADR-022 — Optional semantic retrieval

- **Status** — GUIDE_CONDITIONAL / DESIGN_OPEN
- **Affected milestones** — M10, M12
- **Context** — V3 defers pgvector until keyword recall is measured.
- **Decision** — Evaluate optional semantic retrieval only if M10 misses the approved baseline target.
- **Rationale** — Keeps the MVP free of embedding backfill and freshness costs.
- **Alternatives** — Keep keyword search or introduce hybrid retrieval after review.
- **Consequences** — Approve embedding model, index rollout and bounded snippets if M12 is authorized.

## ADR-023 — Exact dependency baseline

- **Status** — BASELINE SELECTED / VERIFICATION PENDING
- **Affected milestones** — M0, M11

| Component | Version | Status |
| --- | --- | --- |
| Java | 21 LTS | Selected |
| Spring Boot | 4.2.0 | Selected |
| Spring AI BOM | 2.1.0 | Selected |
| Maven Wrapper | 3.3.4 | Selected |
| Maven distribution | 3.10.2 | Candidate |
| PostgreSQL | 16.16 | Candidate |
| Flyway core and PostgreSQL module | 12.11.0 | Candidate |
| PostgreSQL JDBC | 42.7.14 | Candidate |
| Testcontainers | 2.0.5 | Candidate |
| WireMock | 3.13.2 | Candidate |

In authorized M0, verify Wrapper integrity and Java 21 execution, the effective POM and resolved dependency and plugin graph, the PostgreSQL image, and clean verification with real PostgreSQL and WireMock. Resolve the selected provider starter and its transitive SDK in M0. Exact provider behavior requires subsequent runtime tests. Escalate incompatible pins or conflicting requirements before changing the baseline.

## Dependency compatibility candidate

Historical PRE-M0 candidate checked on 2026-11-29. See ADR-023 for the selected baseline. The Spring pair is pinned to versions used together upstream. This candidate was superseded.

| Component | Candidate | Evidence and constraints |
| --- | --- | --- |
| Java | Temurin 21.0.13.1 | Local Java and Javac passed by explicit path. Boot 3.5 supports Java 21. [Spring Boot system requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) |
| Spring Boot | 3.5.15 | Spring AI 1.1.8 upstream explicitly upgrades to this Boot release. The 3.5 line needs Maven ≥3.6.3. [Spring AI 1.1.8 announcement](https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/) · [Boot BOM](https://central.sonatype.com/artifact/org.springframework.boot/spring-boot-dependencies/3.5.15) |
| Spring AI | 1.1.8 | Apply its BOM to the authorized provider starter. Review provider-specific auto-configuration and tool loop behavior. [Spring AI compatibility table](https://github.com/spring-projects/spring-ai#readme) · [Spring AI 1.1.8 release](https://github.com/spring-projects/spring-ai/releases/tag/v1.1.8) |
| Maven | 3.10.2 via Wrapper 3.3.4 | Existing staged distribution and wrapper pins. Apache lists Maven 3.10.2 GA with Java 8 minimum. It meets the guide’s 3.9+ floor. Actual Wrapper download and execution are unverified. [Apache Maven release history](https://maven.apache.org/docs/history.html) |
| Flyway | 11.7.2 | Boot 3.5.15 BOM version. Use matching `flyway-core` and `flyway-database-postgresql`. Redgate lists PostgreSQL 16 support and a separate PostgreSQL module. [Boot BOM](https://central.sonatype.com/artifact/org.springframework.boot/spring-boot-dependencies/3.5.15) · [Redgate database support](https://documentation.red-gate.com/flyway/getting-started-with-flyway/system-requirements/supported-databases-and-versions) · [PostgreSQL module](https://documentation.red-gate.com/flyway/reference/database-driver-reference/postgresql-database) |
| PostgreSQL | 16.16 | Released security update within the guide’s major version. The guide’s floating pgvector image tag has an unverified variant and digest. [PostgreSQL 16.16 release notes](https://www.postgresql.org/docs/release/16.16/) · [Version support policy](https://www.postgresql.org/support/versioning/) |
| Testcontainers | 1.21.4 | Boot 3.5.15 imports this Testcontainers BOM. Use the single aligned BOM and confirm real Docker and PostgreSQL startup. [Boot BOM](https://central.sonatype.com/artifact/org.springframework.boot/spring-boot-dependencies/3.5.15) · [PostgreSQL module](https://java.testcontainers.org/modules/databases/postgres/) |
| WireMock | 3.13.2 standalone | Upstream documents the shaded `org.wiremock:wiremock-standalone` option. Test scope and a runtime smoke test still matter. [WireMock installation documentation](https://wiremock.org/docs/download-and-installation/) |

Spring’s project portfolio distinguishes newer 3.5/1.1 patches as enterprise releases. Open-source maintenance and vulnerability remediation for this exact candidate are unresolved. Review the support policy and an actively supported matching release line before making a production pin. This research verified upstream release alignment and managed versions. Exact dependency resolution, plugin behavior under Maven 3.10.2, startup per role, the provider starter, Flyway against the exact server patch, Docker API compatibility, image tags/digests and WireMock classpath behavior remain unverified. [Spring project release portfolio](https://spring.io/projects/)


## PRE-M0 compatibility recommendation

Verified 2026-11-29. The previous public Boot 3.5.15 / AI 1.1.8 combination was aligned upstream, but subsequent maintenance for the 3.5 and 1.1 lines is listed as enterprise. Boot 3.4 is also listed with enterprise updates. Retain the earlier matrix above as historical evidence. The table records the recommendation as researched on that date. ADR-023 records the final selection and remaining candidate pins. [Spring release calendar](https://spring.io/projects/) · [Spring AI 2.1.0 GA and Boot 4.2 alignment](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)

| Component | Recommended pin | Compatibility evidence |
| --- | --- | --- |
| Java | Temurin 21.0.13.1, compile for Java 21 | Both binaries ran by explicit path. Boot 4.2 supports Java 17–27 and Maven 3.6.3+. [System requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html) |
| Boot / Spring AI | 4.2.0 / 2.1.0 | Public GA pair. Use Boot dependency management and import `org.springframework.ai:spring-ai-bom:2.1.0`. Exact POMs retrieved from Central. [Boot BOM](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/4.2.0/spring-boot-dependencies-4.2.0.pom) · [AI BOM](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-bom/2.1.0/spring-ai-bom-2.1.0.pom) |
| Maven / Wrapper | 3.10.2 / 3.3.4, only-script | Keep staged pins. Maven 3.10.2 is maintained GA, requires Java 8 or later and clears the Boot and V3 floors. Verify distribution integrity, launch and plugins in the Java 21 session. [Maven history](https://maven.apache.org/docs/history.html) · [Wrapper](https://maven.apache.org/wrapper/) |
| PostgreSQL / JDBC | 16.16 / 42.7.14 | Supported server patch and Boot-managed JDBC driver. Verify the image tag and digest before use. [PostgreSQL support](https://www.postgresql.org/support/versioning/) · [Boot managed coordinates](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| Flyway | 12.11.0 | Boot-managed. Use the Boot Flyway starter and matching OSS `org.flywaydb:flyway-database-postgresql` with PostgreSQL JDBC. PostgreSQL 16 is supported. [Boot Flyway POM](https://central.sonatype.com/artifact/org.springframework.boot/spring-boot-flyway) · [Redgate PostgreSQL module](https://documentation.red-gate.com/flyway/reference/database-driver-reference/postgresql-database) · [Supported versions](https://documentation.red-gate.com/fd/database-version-support-143754067.html) |
| Testcontainers | 2.0.5 | Boot-managed. Use test-scope `org.testcontainers:testcontainers-postgresql` and `testcontainers-junit-jupiter` where needed. The 2.x series raised the default Docker API to 1.44 in 2.0.2. The previous 1.21.4 also addressed recent Docker Engine changes. Exact daemon compatibility awaits its API range and a real PostgreSQL startup. [2.0.2 release](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.2) · [1.21.4 release](https://github.com/testcontainers/testcontainers-java/releases/tag/1.21.4) · [Docker API matrix](https://docs.docker.com/reference/api/engine/) |
| WireMock | 3.13.2 | Public stable `org.wiremock:wiremock-standalone` in test scope. Its Java 11 baseline is below Java 21 and its shaded dependencies reduce Jetty/Jackson clashes. Verify startup and an HTTP exchange on the resolved classpath. [WireMock downloads](https://wiremock.org/docs/download-and-installation/) · [Central POM](https://repo.maven.apache.org/maven2/org/wiremock/wiremock-standalone/3.13.2/wiremock-standalone-3.13.2.pom) |

Boot 4.2 / AI 2.1 offers public maintenance and newer provider integration. The trade-off is a major departure from the Boot 3.4 guide, including modular Boot starters and test modules, Spring Framework 7.1, Jackson 3 defaults, renamed Testcontainers modules and a changed Spring AI tool loop. Review V3 examples against these APIs before implementing each affected milestone. [Boot 4 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide) · [Boot 4.2 release notes](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.2-Release-Notes) · [Spring AI tool calling](https://docs.spring.io/spring-ai/reference/api/tools.html)

## ADR-024 — Gemini Flash provider

- **Status** — SELECTED / INTEGRATION VERIFICATION PENDING
- **Decision** — Use Google Gemini Developer API with model `gemini-3.8-flash` and `org.springframework.ai:spring-ai-starter-model-google-genai` managed by the Spring AI BOM. Use the free tier initially. Use mocked LLM responses in automated tests and synthetic data only in separately authorized live model tests. Keep the provider key worker-only when live access is authorized. Paid inference requires explicit authorization. Prohibit automatic paid fallback. [Gemini pricing](https://ai.google.dev/gemini-api/docs/pricing)
- **Pending** — Verify endpoint, model availability, project eligibility and quotas, tool round trips, structured output, usage mapping, timeouts, cancellation and retry counts at the authorized milestones. Keep real repository content, personal data, confidential material and secrets out of free-tier requests. [Compatibility handoff](handoffs/PRE-M0-COMPATIBILITY.md#gemini-developer-api)

## ADR-025 — PRE-M0 approved correction directions

| Erratum | Approved direction |
| --- | --- |
| E01 | Use exactly one runtime role per process, including locally. Reject combined role activation. |
| E02 | Define explicit required and forbidden credentials for API, worker and executor. Activate credentials only when the authorized milestone introduces the owning capability. |
| E03 | Isolate provider, OAuth and other role-owned auto-configuration. Verify independent startup and bean isolation. |
| E04 | Require explicitly supplied database credentials for application and Compose. Prohibit password fallbacks and committed secrets. |
| E05 | Use ADR-023 and validate the effective dependency graph in M0. |

See ADR-027 for credential ownership and E31 readiness.

## ADR-026 — Package-by-feature layout

- **Status** — APPROVED FOR M0.1
- **Decision** — Use `com.akshay.triageagent` as the root for the application entry point and tests. Organize production code by feature within one artifact. Create packages when their features are implemented.

| Package | Responsibility |
| --- | --- |
| `config` | Typed settings and runtime role wiring |
| `common` | Shared types and utilities with established callers |
| `webhook` | Signed webhook intake and validation |
| `queue` | PostgreSQL queue and leasing |
| `github` | GitHub client boundaries |
| `agent` | Read-only triage and proposal generation |
| `approval` | Review and approval workflow |
| `execution` | Execution of approved writes |
| `observability` | Telemetry and operational visibility |

## ADR-027 — Runtime readiness and capability-stage credentials

- **Status** — DESIGN DIRECTION APPROVED / IMPLEMENTATION VERIFICATION PENDING
- **Readiness** — Confirm PostgreSQL is usable before API startup. Only the API runs Flyway. Require a usable migrated schema before worker or executor processing. Use bounded startup waits and fail with a clear, secret-free diagnostic when readiness cannot be established. The exact readiness probes and time limits belong to the later authorized startup work.
- **Credential policy** — Require explicitly supplied database credentials for all roles. Allow and require each role-specific credential only once its authorized capability needs it. Forbid other role-specific credentials by default.

| Role | Credential | Capability stage |
| --- | --- | --- |
| API | Database credentials | Database connectivity |
| API | Webhook secret | M2 webhook handling |
| API | OAuth credentials | M7 authentication |
| Worker | Database credentials | Database connectivity |
| Worker | GitHub read credential | When the relevant GitHub integration is introduced |
| Worker | Gemini API key | M5 AI integration, when live access is authorized |
| Executor | Database credentials | Database connectivity |
| Executor | GitHub execution credential | M8 approved writes |

- **Privilege review** — V3’s M11 Compose example gives the API a GitHub read token. Raise any conflicting capability requirement for technical review before granting API access or any other additional privileges.
- **Verification workflow** — The developer runs Docker, Compose and Testcontainers checks from IntelliJ and records actual commands and outcomes. Codex uses the per-invocation Java 21 initialization for infrastructure-independent Maven checks.
- **Scope** — M0.1 records this contract. Readiness and credential validation are deferred to later authorized work.

## ADR-028 — Canonical role and configuration namespaces

- **Status** — IMPLEMENTED IN M0.2 / STARTUP ENFORCEMENT PENDING
- **Decision** — Use `triage.runtime.role` (`TRIAGE_RUNTIME_ROLE`) as the only role selector. M0.3 derives the role profile from the bound selection and rejects conflicting or mixed role profiles. Other Spring profiles can describe an environment.
- **Configuration** — Require separate GitHub owner and repository name values and derive `owner/name` from them. Keep datasource values under the standard Spring Boot namespace. Bind capability-stage credentials to a redacted application record and wire them into the owning capability only when it is authorized. [M0.2 configuration mapping](handoffs/M0.2.md#configuration-and-environment)
- **Validation** — Use the V3 agent and queue defaults. Require positive durations and a heartbeat interval shorter than the lease so a healthy worker has time to renew it. A supplied OAuth configuration must contain both parts. The datasource presence check uses Boot’s datasource properties and reports only the missing property name.

## Further decisions before affected milestones

- M0 E29 — Existing ignore-rule checks cover local role files and sanitized examples. Preserve those rules and verify the actual filenames once selected. Additional scanning requires separate authorization if proposed.
- M0 E31 — Implement and verify the approved readiness direction in ADR-027 after authorization. Resolve the M11 API health contract separately.

- M2–M3: business-key canonicalization, replay serialization, charged attempt semantics and lease failure boundaries. See E06–E11.
- M4: isolated smoke strategy, HTTP error classification and code search spike outcome. See E12–E13.
- M5–M6: provider runtime verification, hard invocation controls, budget accounting, snapshot serialization, staging order, sanitizer and archive safety. See E14–E20.
- M7–M9: reviewer identity and stale confirmation, approval integrity, stale retry rejection, aggregation ordering, ambiguous write reconciliation and optional webhook reconciler. See E21–E26 and E32.
- M10–M12: replay identity, sanitization policy and optional embedding design. See E27–E30.
