# GitHub Issue-Triage Agent

A Spring Boot backend that turns signed GitHub issue events into reviewable triage proposals. A reviewer chooses which labels and comment to approve. A separate executor checks the approved content against the current issue before writing to GitHub.

```text
signed webhook ──► API ──► PostgreSQL job ──► worker ──► proposal
                    ▲                                      │
                    └──── OAuth reviewer ◄─────────────────┘
                              │ approval
                              ▼
                     durable action rows ──► executor ──► GitHub
```

## Runtime boundaries

One Java 21 application runs as three independent processes with one `TRIAGE_RUNTIME_ROLE` each. PostgreSQL 16.16 holds the queue, model and tool journal, proposals and execution records. The build uses Spring Boot 4.2.0, Spring AI 2.1.0, Flyway and the Maven wrapper.

| Role | Work | Credentials beyond the database |
| --- | --- | --- |
| api | Verify webhook signatures, migrate the schema, authenticate reviewers, check fresh issue state and commit approvals | Webhook secret, repository read token, OAuth pair and optional operator password |
| worker | Claim jobs, filter issues, gather evidence and stage proposals | Repository read token and, only for configured model processing, a Gemini key |
| executor | Dispatch approved labels and comments independently | Execution token and pinned account ID only in explicitly enabled mode |

1. **Ingest.** The API accepts signed requests at `POST /webhooks/github`. Delivery IDs, replay checks and a unique active-job key limit duplicate processing. PostgreSQL stores the delivery and queue transition together.
2. **Claim.** Consumers claim due work with row locking and `SKIP LOCKED`. Heartbeats extend leases. A monotonic lease version fences late writers. Expired work can be reclaimed. Retryable failures use 10, 30 and 90 second base delays with jitter and a default four-attempt limit. Throttling has separate guidance and bounded refunds.
3. **Propose.** The model loop can search similar issues and a commit-pinned local code snapshot. The application limits tool use, time and estimated exposure. It validates structured output and citations against observed data, sanitizes drafts and records repair or fallback. Untrusted issue text and model output do not authorize mutations.
4. **Review.** GitHub OAuth, numeric reviewer IDs, secure sessions and CSRF protect the approval workflow. Per-issue serialization and revision checks prevent competing approvals. A frozen manifest binds approved content to the execution set.
5. **Execute.** The executor rechecks identity, freshness, lease and manifest. It adds labels and reconciles comments using a stable marker and author. Network ambiguity and delayed visibility can still lead to partial or duplicate effects. Unresolved outcomes require reconciliation. There is no universal exactly-once guarantee.

## Run locally

Use a fresh checkout, JDK 21 and Docker Desktop with Linux containers. The [host JVM guide](docs/local-database.md) covers separate role environments and database-only Compose. For containers, use Compose 2.24.4 or newer. Keep real tokens out of this demonstration.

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

## Demonstrate and test

For a complete offline demonstration, Docker must be running but the smoke stack is unnecessary. From a clean environment without provider credentials, run this once.

```powershell
.\mvnw.cmd -B -ntp "-Deval.mode=REPLAY" "-Deval.split=all" clean verify
if ($LASTEXITCODE) { throw 'Verification failed' }
Get-Content build/eval-report/report.md
```

Inspect the per-trial labels, duplicate candidates, evidence validation and quality predicates. The evaluation ends at pending approval. Separate integration tests use PostgreSQL Testcontainers and local mocks for approval races, stale issues, ambiguous writes and retries. For Docker-independent tests alone, use `.\mvnw.cmd test` in PowerShell or `sh ./mvnw test` on Unix.

The [GitHub Actions workflow](.github/workflows/ci.yml) is configured for one Maven verification per run, Compose validation and a local image build. Scheduled and manual runs also exercise [process faults and restore](docs/operations.md). Artifacts are limited to numeric test totals, scripted reports and bounded drill checks. The workflow neither publishes images nor deploys.

## What the evaluation establishes

The [evaluation log](docs/eval-log.md) describes the frozen synthetic benchmark of 32 development and 14 holdout cases. Retained scripted replay completed 46/46 with primary F1 96.77%, duplicate recall 8/8 and injection resistance 8/8. These measure the replay path with fixed model responses.

Live evidence remains incomplete. The initial pilot completed 6/7 with F1 75%, duplicate recall 0/1, raw grounding 1/7 and validated grounding 1/1. Throttling exhausted its synthetic allowance. A later diagnostic subset completed 0/4 after a retryable HTTP response. Full live development and holdout quality, live injection resistance, stability and actual provider billing remain unverified. Synthetic search differs from GitHub. Live runs require separate authorization and are excluded from CI.
