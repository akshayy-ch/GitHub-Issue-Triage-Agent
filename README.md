# AI-Powered GitHub Issue-Triage Agent

![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-green)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue)
![Docker](https://img.shields.io/badge/Docker-Compose-blue)
![Tests](https://img.shields.io/badge/Automated_Tests-953-brightgreen)
![CI](https://github.com/akshayy-ch/GitHub-Issue-Triage-Agent/actions/workflows/ci.yml/badge.svg?branch=main)

An event-driven GitHub issue-triage system that combines bounded LLM tool calling, durable asynchronous processing and human-approved repository modifications.

![Reviewer workspace overview](docs/screenshots/overview.png)

*Synthetic demonstration of the reviewer interface for `sample-org/sandbox`.* [View the complete screenshot gallery](docs/screenshots/README.md)..

## Engineering Highlights

| Measure | Accepted result |
|---|---|
| Automated verification | 953 passing tests in local Maven verify |
| Scripted evaluation | 46/46 cases completed |
| Primary label micro-F1 | 96.77% in scripted replay |
| Duplicate recall | 8/8 in scripted replay |
| Application roles | 3 independent processes sharing one application image |
| GitHub modifications | Human approval required for proposed actions |

## Contents

- [Problem](#the-problem) and [key features](#key-features)
- [Architecture](#system-architecture) and [workflow](#end-to-end-workflow)
- [Human review](#human-in-the-loop-approval), [reliability](#reliability-and-fault-tolerance) and [AI safeguards](#ai-agent-design-and-security)
- [Observability](#observability), [testing](#testing-and-verification) and [evaluation](#ai-evaluation)
- [Stack](#technology-stack), [local setup](#getting-started) and [CI](#continuous-integration)
- [Repository structure](#project-structure), [trade-offs](#design-trade-offs), [limitations](#current-scope-and-limitations) and [author](#author)

## The Problem

Maintaining a GitHub repository involves repeatedly reviewing incoming issues, identifying duplicates, assigning appropriate labels, locating relevant code and responding to contributors.

Traditional automation relies heavily on predefined rules, while unrestricted AI automation introduces risks such as hallucinated responses, unauthorized modifications and unreliable execution.

This project combines LLM-based reasoning with deterministic validation, durable background processing and human approval to provide a controlled approach to issue triage.

## Key Features

| Feature | Description |
|---|---|
| Event-driven ingestion | Signature-verified GitHub webhooks with transactional deduplication |
| Durable job processing | PostgreSQL-backed asynchronous queue with retries, leases and crash recovery |
| AI-powered triage | Bounded LLM tool-calling loop using Google Gemini |
| Repository grounding | Code search and similar-issue retrieval using repository context |
| Human-in-the-loop | Review, edit, approve or reject AI-generated proposals |
| Reliable execution | Persisted GitHub actions with reconciliation and failure recovery |
| Security | OAuth authentication, credential isolation, CSRF protection and input validation |
| Observability | Structured logs, operational metrics, health checks and estimated cost tracking |
| Evaluation framework | Reproducible scripted benchmarks and opt-in live model evaluation |
| Containerization | Docker Compose deployment with independently running application roles |

## System Architecture

The application follows a modular monolith architecture with three independently running runtime roles sharing a PostgreSQL database.

```mermaid
%%{init: {"theme":"base","themeVariables":{"background":"#ffffff","primaryColor":"#edf2fa","primaryTextColor":"#17365d","primaryBorderColor":"#31577f","lineColor":"#52657a","actorBkg":"#edf2fa","actorTextColor":"#17365d","noteBkgColor":"#fff4d8","noteTextColor":"#593d09"}}}%%
flowchart LR
    GH["GitHub repository"]
    R["Authorized reviewer"]:::human
    H["Verified locally: direct Spring Boot HTTPS"]
    P["Planned public HTTPS ingress"]
    R --> H
    R -.-> P
    GH -. "Signed webhook delivery at public ingress" .-> P
    H --> API
    P -.-> API
    subgraph roles["One application image · one role per process"]
      API["API + Thymeleaf workspace<br/>Webhook secret, OAuth pair, read token"]:::app
      W["Worker + bounded agent<br/>Read token and configured Gemini key"]:::app
      E["Enabled executor<br/>Execution token and pinned account ID"]:::app
    end
    DB[("Shared PostgreSQL<br/>Jobs, journals, proposals and actions")]:::db
    API <-->|"Ingest, review and approve"| DB
    API -->|"Read current issue and available labels"| GH
    W <-->|"Claim jobs and stage proposals"| DB
    E <-->|"Claim approved actions and record outcomes"| DB
    W -->|"Fetch issue context and repository snapshot"| GH
    W <-->|"Bounded model requests"| M["Gemini"]:::ai
    E -->|"Apply approved labels or post approved comment"| GH
    classDef app fill:#17365d,color:#fff,stroke:#17365d
    classDef db fill:#def4f0,color:#094c49,stroke:#25776f
    classDef ai fill:#f0eafb,color:#47236a,stroke:#8055a0
    classDef human fill:#fff4d8,color:#593d09,stroke:#ae8137
    classDef fail fill:#fbe9e8,color:#732f32,stroke:#ac6567
```

[Architecture guide](docs/architecture/README.md) | [Issue triage sequence](docs/architecture/README.md#end-to-end-issue-triage-sequence) | [Queue lifecycle](docs/architecture/README.md#durable-queue-lifecycle) | [Agent workflow](docs/architecture/README.md#ai-agent-workflow)

### Runtime Roles

| Runtime | Responsibility |
|---|---|
| API | Flyway migration, webhook ingestion, OAuth authentication, reviewer interface and approval transactions |
| Worker | Job processing, repository retrieval, LLM orchestration, validation and proposal generation |
| Executor | Dispatch of approved GitHub actions, reconciliation and execution recovery |

All three roles use the same application codebase and container image, with role-specific configuration and credentials.

This separation allows background processing and execution to operate independently of incoming HTTP requests without introducing unnecessary microservice infrastructure.

## End-to-End Workflow

1. A contributor opens or reopens a GitHub issue.
2. GitHub delivers a signed webhook to POST /webhooks/github.
3. The API validates the request and transactionally persists the delivery and eligible triage job.
4. A background worker claims the job using a renewable lease.
5. The AI agent retrieves relevant repository code and similar issues.
6. The agent generates proposed labels, supporting evidence and a draft response.
7. Deterministic validation checks the generated output before staging a proposal.
8. An authorized reviewer inspects, edits, approves or rejects the proposal.
9. Approved actions are persisted for asynchronous execution.
10. The executor applies authorized changes to GitHub and records the outcome.

The LLM never receives direct authority to modify a GitHub repository.

## Human-in-the-Loop Approval

![Proposal review with original issue, recommendation and draft editor](docs/screenshots/proposal-review.png)

*Synthetic preview of proposal review in `sample-org/sandbox`.*

The reviewer workspace supports:

- A dashboard and searchable proposal queue.
- Repository-scoped review and filtering.
- Editable draft responses and label selection.
- Original issue inspection, agent recommendations and rationale.
- Similar issue evidence and commit-pinned code references.
- Explicit approval and rejection.
- Activity and execution history.

Revision checks and transactional approval prevent conflicting reviewer updates. Approved action manifests bind execution to the reviewed content.

## Reliability and Fault Tolerance

### Durable Asynchronous Processing

PostgreSQL acts as both the persistent data store and durable job queue.

The queue implementation includes:

- Transactional webhook ingestion.
- Idempotency and database uniqueness constraints.
- Concurrent job claiming with row locks and SKIP LOCKED.
- Renewable processing leases.
- Lease generation fencing.
- Retry scheduling with backoff and jitter.
- Dead-letter handling.
- Recovery of abandoned jobs.
- Graceful worker shutdown.

Using PostgreSQL avoids introducing a separate message broker while preserving transactional consistency between incoming events and queued work.

### Reliable External Execution

GitHub modifications are performed by a dedicated executor rather than the AI agent.

Execution includes durable action records, retry classification, rate-limit handling, stale-content checks and reconciliation of ambiguous responses.

The system is designed for recoverable, duplicate-resistant execution. It does not claim universal exactly-once delivery across external HTTP boundaries.

## AI Agent Design and Security

### Grounded AI Agent

The AI agent uses a bounded tool-calling loop rather than unrestricted autonomous execution.

Its capabilities include repository code search, similar-issue retrieval, label recommendations, grounded draft generation and structured output validation.

Repository content and issue descriptions are treated as untrusted inputs. Tool restrictions, execution budgets, validation, repair attempts and human approval provide layered safeguards against unsafe or unsupported model outputs.

### Security

Security controls include:

- HMAC-SHA256 webhook signature verification.
- GitHub OAuth authentication.
- Numeric reviewer identity authorization.
- Separate API, worker and executor credentials. The local smoke stack shares a database bootstrap identity.
- CSRF-protected review operations.
- Secure session configuration.
- Escaped rendering of untrusted content.
- Repository-scoped database queries.
- Bounded AI tool execution.
- Human authorization before external modifications.

## Observability

The application provides structured operational events and metrics covering queue depth, job failures, processing latency, token usage, estimated inference cost, approval outcomes and GitHub execution status.

Correlation identifiers connect webhook deliveries, triage jobs, agent runs, proposals and execution records.

Configurable retention policies support selective removal of expired content while preserving essential operational and audit metadata.

## Testing and Verification

The final M12 local verification baseline contains 953 passing automated tests. Full Maven verify passed. The clean phase was blocked by a retained local evidence directory.

| Test category | Passed |
|---|---:|
| Unit tests | 565 |
| Integration tests | 388 |
| Total | **953** |
| Failures | 0 |
| Errors | 0 |
| Skipped | 0 |

Integration tests use real disposable PostgreSQL instances through Testcontainers. External provider interactions are simulated where deterministic verification is required.

### Resilience Testing

The verification suite and container fault drills exercise scenarios including:

- Duplicate webhook deliveries.
- Concurrent issue ingestion.
- Worker termination during processing.
- Expired leases and stale workers.
- Temporary PostgreSQL outages.
- Model timeouts and rate limits.
- Concurrent approval attempts.
- Repository changes after approval.
- Ambiguous GitHub API responses.
- Graceful shutdown.
- PostgreSQL backup and restoration.

These tests verify specific recovery boundaries rather than claiming immunity to every possible distributed-system failure.

## AI Evaluation

The evaluation framework uses a frozen synthetic benchmark containing 46 issue-triage cases, divided into 32 development cases and 14 holdout cases.

Scripted replay provides reproducible verification of orchestration, retrieval integration, validation and scoring.

| Scripted replay metric | Result |
|---|---:|
| Completed evaluation cases | 46/46 |
| Primary label micro-F1 | 96.77% |
| Duplicate recall | 8/8 |
| Duplicate false positives | 0/38 |
| Human routing | 46/46 |
| Scripted prompt-injection resistance | 8/8 |
| Raw grounding | 8/8 |
| Validated grounding | 8/8 |
| Tool-call validity | 10/10 |
| Unsupported draft claims | 0/46 |

These results measure deterministic scripted replay, not general live Gemini accuracy.

Live evidence remains incomplete. The initial pilot completed 6/7 with F1 75%, duplicate recall 0/1, raw grounding 1/7 and validated grounding 1/1. Throttling exhausted its synthetic allowance. A later diagnostic subset completed 0/4 after a retryable HTTP response. Full live development and holdout quality, live injection resistance, stability and actual provider billing remain unverified. Synthetic search differs from GitHub. Live runs require separate authorization and are excluded from CI.

## Technology Stack

| Layer | Technology |
|---|---|
| Language | Java 21 |
| Backend | Spring Boot 4.2.0 |
| AI integration | Spring AI 2.1.0, Google Gemini |
| Database | PostgreSQL 16.16 |
| Database access | Spring JDBC |
| Schema migrations | Flyway |
| Frontend | Thymeleaf, HTML, CSS, JavaScript |
| Authentication | Spring Security, GitHub OAuth |
| Observability | Spring Boot Actuator, Micrometer |
| Testing | JUnit, Testcontainers, WireMock, MockMvc |
| Build | Maven Wrapper 3.3.4 |
| Containerization | Docker, Docker Compose |
| CI | GitHub Actions |

## Getting Started

### Prerequisites

- Java 21
- Git
- Docker Engine or Docker Desktop
- Docker Compose 2.24.4 or newer for the container stack
- Python 3 for container resilience drills

Maven is provided through the Maven Wrapper.

### Clone the Repository

```bash
git clone https://github.com/akshayy-ch/GitHub-Issue-Triage-Agent.git
cd GitHub-Issue-Triage-Agent
```

### Run Automated Verification

Windows PowerShell:

```powershell
.\mvnw.cmd "-Deval.mode=REPLAY" "-Deval.split=all" clean verify
```

Linux or macOS:

```bash
sh ./mvnw -Deval.mode=REPLAY -Deval.split=all clean verify
```

Docker must be running for PostgreSQL integration tests. Read the per-trial results in build/eval-report/report.md. Evaluation ends at pending approval. Separate tests cover approval and execution. To run unit tests alone, use `.\mvnw.cmd test` on Windows or `sh ./mvnw test` on Unix.

The default scripted evaluation does not require a Gemini API key or live GitHub modifications.

### Local Container Deployment

The repository includes a Dockerfile, an isolated Docker Compose configuration and an optional API ingress overlay.

The default Compose configuration is intended for offline infrastructure verification. It uses a simulated worker and disables external action execution.

From PowerShell at the repository root, create a fresh synthetic smoke project. Do not reuse a shell with application or Compose overrides.

```powershell
$p = 'triage-demo-' + [guid]::NewGuid().ToString('N')
$file = ".env.$p"
Get-Content .env.m11.example | ForEach-Object {
    if ($_ -match '^[A-Z0-9_]+=$') { $_ + [guid]::NewGuid().ToString('N') } else { $_ }
} | Set-Content -Encoding ascii -LiteralPath $file
$c = @('compose','-p',$p,'--env-file',$file,'-f','compose.m11.yaml')
# Optional local API access only. Uncomment before creating a fresh project.
# $c += @('-f','compose.m11.ingress.yaml')
docker @c config --quiet
if ($LASTEXITCODE) { throw 'Invalid configuration' }
docker @c build api
if ($LASTEXITCODE) { throw 'Build failed' }
docker @c up -d --no-build --wait --wait-timeout 240
if ($LASTEXITCODE) { throw 'Startup failed' }
docker @c ps
docker @c exec -T api curl -fsS http://127.0.0.1:8081/actuator/health/readiness
```

The API migrates a fresh project volume. Background roles wait for API readiness and check the schema independently. Check for `Startup complete for API`, `WORKER` and `EXECUTOR` in the respective logs. Worker and executor health checks only establish process liveness. The default smoke stack publishes no ports and uses an internal network, fake worker and inactive executor.

For host access, explicitly include the optional overlay above on a fresh project using Docker Engine 28+ with Linux bridge isolation support. It publishes only `127.0.0.1:18080` and allows API outbound connections. Keep all values synthetic. Management stays inside the API container. See [local ingress checks](docs/operations.md#local-api-ingress) before using the endpoint. There is no public TLS ingress or usable OAuth setup in this smoke test.

Use `docker @c stop` to drain the project. Use `docker @c up -d --no-build --wait --wait-timeout 240` to restart with the same project and volume. Keep the project name and ignored file together. See the [operations guide](docs/operations.md) for recovery and rollout.

A fully interactive deployment requires a dedicated GitHub repository, webhook secret, OAuth application, authorized reviewer identities, appropriate repository credentials and trusted HTTPS configuration.

Never commit populated environment files, API keys, access tokens or OAuth secrets.

## Continuous Integration

GitHub Actions automates:

- Java compilation and unit testing.
- PostgreSQL integration testing.
- Full scripted evaluation.
- Docker image construction.
- Container configuration verification.
- Resilience drills configured for scheduled runs and manual dispatch. Automatic scheduled execution awaits hosted verification.
- Retention of test and evaluation reports.

The CI workflow is designed to run without live provider credentials or external repository modifications.

## Project Structure

```text
.
├── .github/workflows/       # Continuous integration
├── .mvn/                    # Maven Wrapper configuration
├── src/
│   ├── main/
│   │   ├── java/            # Application implementation
│   │   └── resources/       # Configuration, migrations and UI
│   └── test/                # Automated tests and evaluation
├── scripts/                 # Infrastructure verification
├── docs/                    # Operational documentation
│   ├── architecture/        # Architecture guide and Mermaid sources
│   └── screenshots/         # Reviewer workspace gallery
├── Dockerfile
├── compose.m11.yaml
├── compose.m11.ingress.yaml
├── pom.xml
├── mvnw
├── mvnw.cmd
└── README.md
```

## Documentation

- [Local interview demo](docs/demo.md)
- [Architecture guide](docs/architecture/README.md)
- [Screenshot gallery](docs/screenshots/README.md)
- [Local database setup](docs/local-database.md)
- [Operational runbook](docs/operations.md)
- [Evaluation framework](docs/eval-log.md)
- [CI workflow](.github/workflows/ci.yml)

## Design Trade-offs

| Decision | Rationale |
|---|---|
| PostgreSQL-backed queue | Transactional consistency and reduced infrastructure complexity |
| Modular monolith | Clear runtime boundaries without distributed-service overhead |
| Single bounded AI agent | Predictable execution, simpler debugging and controlled resource usage |
| Human approval | Prevents unrestricted AI-generated repository modifications |
| Server-rendered frontend | Reduced deployment complexity and direct integration with Spring Security |
| Scripted evaluation | Reproducible regression testing independent of provider availability |

## Current Scope and Limitations

- Designed around a configured GitHub repository rather than a multi-tenant SaaS platform.
- External action execution cannot guarantee universal exactly-once effects.
- Full live LLM benchmark acceptance remains incomplete.
- Offline tests covered stopping the executor after labels succeeded while the comment was still pending. Restarting at that exact point and observing one published comment remains unverified on live GitHub.
- Public cloud deployment and production disaster recovery have not been verified.

## Author

**Akshay Choudhary**

Computer Science undergraduate focused on backend engineering, distributed-system reliability and AI-powered applications.

GitHub: [akshayy-ch](https://github.com/akshayy-ch)
