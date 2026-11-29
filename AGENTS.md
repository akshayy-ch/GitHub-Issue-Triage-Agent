# Repository implementation rules

## Scope and approval

- Implement only the explicitly authorized milestone. Never start a future milestone automatically.
- Before implementation, read the original [V3 guide](docs/handoffs/GitHub_Issue-Triage_Agent_Build_Guide_v3.pdf), its [searchable transcription](docs/build-guide.md), [ERRATA.md](ERRATA.md), [decisions.md](docs/decisions.md), [progress.md](docs/progress.md), and relevant previous handoffs.
- Escalate unresolved architectural decisions and contradictory source requirements. Record explicit decisions before implementing affected behavior.
- End each milestone with a detailed implementation handoff, including changes, actual verification results, deviations, blockers and the final Git diff summary. Wait for the technical lead and developer to approve the milestone before advancing.

## Architecture

- Preserve the approved architecture and prefer a modular monolith over unnecessary distributed infrastructure.
- Preserve independent API, worker and executor process roles and their least-privilege credential boundaries.
- The AI agent and triage worker must never execute GitHub writes. GitHub writes require the approved execution workflow and an executor-only write credential.
- Use exactly one runtime role per process, including locally. Reject combined activation and isolate provider, OAuth and other role-owned configuration. Apply the required and forbidden credential matrix as each capability is introduced.
- Justify new infrastructure or dependencies and obtain authorization before adding them.

## Code and database

- Keep package boundaries clear, use constructor injection, and avoid needless abstractions and duplication. Preserve backward compatibility where required.
- Declare transaction boundaries explicitly. Keep external network calls outside database transactions.
- Use structured logging and keep credential values out of logs.
- PostgreSQL is the authoritative persistent store. Manage migrations with Flyway. Add new migrations to evolve applied schemas and never edit an applied migration.
- Use database constraints for critical invariants. Review concurrency, locking and transaction isolation explicitly.

## Build and environment

- Use Java 21 LTS, Spring Boot 4.2.0 and Spring AI BOM 2.1.0 with Maven Wrapper 3.3.4. Preserve V3 architecture and business requirements. Adapt modular starters, testing, Jackson, auto-configuration and Spring AI provider and tool APIs to the pinned release lines. Validate the effective dependency graph during M0. [Selected baseline](docs/decisions.md#adr-023--exact-dependency-baseline)
- Prepend this initialization to each Codex Maven shell invocation.

  ```powershell
  $env:JAVA_HOME = "C:\Users\asus\.jdks\temurin-21.0.13.1"
  $env:Path = "$env:JAVA_HOME\bin;$env:Path"
  ```

- The developer runs Docker Desktop, Compose and Testcontainers checks from the IntelliJ terminal. Docker executable discovery is unavailable inside Codex. Record actual developer-side commands and outcomes in the milestone handoff. Do not skip, weaken or disable Docker-dependent tests.

## Testing

- Never weaken tests to obtain a passing build or remove a failing test without authorization.
- Use real PostgreSQL through Testcontainers for database integration tests and controlled mocks for external services.
- Verify success, failure and concurrency where applicable. Report commands and actual results, including skipped or blocked checks.

## Security

- Require explicitly supplied database credentials. Prohibit fallback passwords and committed secrets.
- Mock LLM responses in automated tests. Use only synthetic data for separately authorized live Gemini Developer API free-tier tests. Keep real repository content, personal data, confidential material and secrets out of free-tier requests.
- Require explicit authorization for paid inference. Disable automatic paid fallback, including when free-tier quotas are exhausted.
- Never hardcode, commit or expose secret values, including in logs and handoffs.
- Treat GitHub issues, comments, repository contents, and LLM outputs as untrusted data. Enforce prompt-injection guardrails in application code.
- Preserve human approval and grant the minimum GitHub permissions for each role.

## Git

- Obtain explicit authorization before committing, pushing, force-pushing, rewriting history, or taking destructive actions.
- Preserve existing developer changes. Report the final Git diff summary, including staged or untracked state relevant to the task.
