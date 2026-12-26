# Operations and recovery

## Inspect before acting

Use the API's loopback management listener on 8081 inside its container. Readiness covers authenticated database access and application readiness. Liveness does not require a working database. Aggregate health can reflect polling or queue conditions. For an authorized operator, GET /actuator/metrics and individual meters require Basic username `operator` and a unique API-only `TRIAGE_OPERATOR_PASSWORD` (16–256 characters). Omission disables access. Never publish the listener or put credentials in arguments.

Watch queue depth, oldest pending age, dead letters, executor polling, retry trends, latency and estimated model exposure. Use sanitized correlation IDs and the startup markers. Avoid payloads, tokens, full environment dumps and resolved Compose output. Inspect only necessary columns through an authenticated read-only database session.

```sql
SELECT id, status, error_class, attempt_count, lease_version, next_run_at
FROM triage_jobs WHERE status IN ('DEAD_LETTER','RETRY_WAIT') ORDER BY updated_at DESC LIMIT 20;
SELECT id, proposal_id, action_type, error_class, lease_version, next_run_at
FROM action_executions WHERE status = 'DEAD_LETTER' ORDER BY updated_at DESC LIMIT 20;
```

## Recover safely

- Pause new claims by gracefully stopping the affected role in its identified project. Allow the 150-second application grace period. Leave PostgreSQL available until drains finish. Restart database, API, then background roles. Inspect recovered leases and pending work.
- For a dead job, diagnose the bounded error class, fix the cause and check for a newer active job, proposals or effects. There is no general job-retry endpoint. For an owner-authorized database recovery, quiesce workers, save the original row and obtain a backup. In one transaction lock the exact dead job and verify its observed generation, original delivery, retry budget and absence of competing work. A reviewed conditional transition must match ID, DEAD_LETTER and lease version, preserve the fencing counter and history, reset the charged budget and terminal timing fields, and schedule PENDING. Roll back unless exactly one row changes. Never reset throttles to evade quotas. Review lifetime claim limits before release.
- For a failed execution, inspect the proposal and both siblings. Use the authenticated reviewer retry for eligible known failures after correcting the cause. For OUTCOME_UNKNOWN use check-only reconciliation by marker and author. Never reset execution rows directly. Escalate conflicting or invisible effects. Stale work needs fresh review. A successful sibling remains durable.
- After a webhook outage, check GitHub delivery history and existing jobs. Request manual redelivery of the original failed delivery only after recovery and authorization. Validate the response and resulting job disposition. Replay controls can suppress duplicates. There is no automatic delivery reconciler.

## Release controls

Keep repository reads scoped to Issues and Contents. Stop affected roles, replace read credentials independently and verify grants before retiring old tokens. For mutation rotation, pause dispatch, reconcile uncertain effects, verify the replacement account ID and minimum grants, then resume under supervision. Coordinate webhook secret replacement with the GitHub endpoint, restart API and check failed deliveries during the cutover. Never bypass signatures.

Before connected deployment, require private database networking and reviewed role grants, managed secrets, verified platform image digests and a trusted TLS terminator. Preserve the public host and exact HTTPS callback `/login/oauth2/code/github`, reject untrusted forwarding headers and block direct backend access. The local stack shares an isolated PostgreSQL bootstrap identity. Production grants, external traffic and billing require independent approval.

Schedule daily custom-format pg_dump backups under a restricted account, encrypt off-host, monitor completion and test restores in an isolated database. Include role/grant recovery separately. Validate Flyway history, counts, approval manifests and pending actions before reconnecting any consumer. Fix migration failures with a reviewed forward migration. Never edit applied SQL or clean the live schema. Begin with a week of shadow comparisons, then supervised approval on one repository before considering wider use.

## Local API ingress

Use the [fresh project setup](../README.md#run-locally) with both files in order. The standalone base has no published ports. The optional `compose.m11.ingress.yaml` adds a normal bridge for API publication and retains its database connection on the internal network. It selects [isolated gateway mode](https://docs.docker.com/engine/network/port-publishing/) on the internal IPv4 bridge so the host has no bridge address there. Only API joins the extra network. PostgreSQL, worker and executor have no host port or external bridge. Docker administrators still control containers.

The API gains potential outbound connectivity through the new bridge. Use a trusted local machine, synthetic credentials and a fresh project. Keep probes off, worker fake and executor disabled. Never follow OAuth redirects or send real events in this check. Use the same PowerShell session and Compose arguments throughout.

~~~powershell
docker @c port api 8080
docker @c ps
Test-NetConnection 127.0.0.1 -Port 18080 -InformationLevel Quiet
curl.exe -q --noproxy '*' --silent --show-error --max-time 5 --output NUL --write-out '%{http_code}' http://127.0.0.1:18080/approvals
curl.exe -q --noproxy '*' --silent --show-error --max-time 5 --output NUL --write-out '%{http_code}' http://127.0.0.1:18080/actuator/health/readiness
~~~

Expect exactly `127.0.0.1:18080`, TCP success, HTTP 302 for approvals and HTTP 403 for management through the application listener. These checks establish local reachability and access boundaries. A real login requires approved HTTPS termination. Never publish management or relax cookie, CSRF or webhook checks. If the engine lacks isolated gateway support, use the offline configuration until an appropriate engine is available.

## Disposable resilience demo

Use Python 3.10+, a local Docker Linux engine and modern Compose (2.24.4+). No existing project name is accepted for fault injection. The script creates an internal, unpublished stack with two fake workers, synthetic values and an inactive executor. It tests worker kill and pause, a 30-second database outage, graceful drain, role restarts, persisted synthetic records and a logical backup restored into a different database. It never performs an authorized GitHub mutation. Real approval and dispatch logic is covered separately against local mocks.

```powershell
python -B scripts/m11_drill.py --run
```

Save the printed project ID. Review `build/<project>/checks.txt` before cleanup. The script retains the project for inspection. Cleanup requires the matching ownership record, container IDs, isolated network and volume. If validation fails, stop and investigate privately. Never substitute a broad prune.

```powershell
$drill = Read-Host 'Exact triage-m11-drill- project ID from this run'
if ($drill -notmatch '^triage-m11-drill-[a-f0-9]{32}$') { throw 'Invalid project' }
Get-Content -LiteralPath "build/$drill/checks.txt"
python -B scripts/m11_drill.py --cleanup $drill
```

Cleanup leaves bounded local evidence, the project image and build caches. The nightly drill runs on a disposable hosted runner. Its temporary dump tests restore mechanics and is unsuitable for production retention.
