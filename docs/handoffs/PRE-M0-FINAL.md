# PRE-M0 final decision handoff

**2026-11-30 · PRE-M0 UNDER_REVIEW · M0 NOT_STARTED**

## Recorded decisions

- The technical lead and developer selected Java 21 LTS, Spring Boot 4.2.0, Spring AI BOM 2.1.0 and Maven Wrapper 3.3.4. Adapt version-specific APIs while preserving V3 architecture and business requirements. [Boot release](https://spring.io/blog/2026/11/19/spring-boot-4-2-0-available-now/) · [Spring AI release](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [Spring projects](https://spring.io/projects/)
- The supporting candidates are Maven 3.10.2, PostgreSQL 16.16, Flyway 12.11.0, PostgreSQL JDBC 42.7.14, Testcontainers 2.0.5 and WireMock 3.13.2. Dependency and image resolution plus runtime checks remain pending. [Decision register](../decisions.md)
- Use Google Gemini Developer API with `gemini-3.8-flash` and `spring-ai-starter-model-google-genai`. Start on the free tier, mock automated LLM responses, and use synthetic data only for separately authorized live tests. Paid inference requires explicit authorization. Automatic paid fallback is prohibited. [Gemini pricing](https://ai.google.dev/gemini-api/docs/pricing)
- Codex initializes Java 21 for each Maven invocation. The developer runs Docker, Compose and Testcontainers verification in IntelliJ and supplies actual results for the milestone handoff. [Repository rules](../../AGENTS.md)

## Approved correction directions

| Erratum | Direction |
| --- | --- |
| E01 | Run one role per process, including locally, and reject combined role activation. |
| E02 | Define required and forbidden credentials per role and activate them at the owning capability's milestone. |
| E03 | Isolate role-owned auto-configuration, including provider and OAuth, and test independent startup. |
| E04 | Require explicit database credentials for application and Compose. Prohibit fallback passwords and committed secrets. |
| E05 | Use the selected Spring baseline and validate the effective dependency graph in M0. |

All five implementation verification statuses are pending. [Errata](../../ERRATA.md)

## Remaining blockers and open decisions

- PRE-M0 acceptance and explicit developer authorization are required before M0.
- E31 requires approval of the host-side PostgreSQL readiness signal, bounded failure behavior and API migration ordering before implementation of the affected gate. The host JVMs are outside Compose dependency ordering. M11 stack readiness remains separate.
- E02 requires the exact required and forbidden credential matrix before implementing validation. Resolve any capability ownership conflict before granting access, including the API read-token example in V3's M11 section.
- E29 has prior passing PRE-M0 ignore checks for representative role and secret paths, sanitized examples and Wrapper paths. Recheck the actual filenames in M0. Any secret-scanning proposal still requires authorization. [Original PRE-M0 handoff](PRE-M0.md#12-actual-verification-results)

## Pending implementation tests

- Verify the Wrapper under Java 21, distribution integrity, effective POM and dependency tree, plugin resolution and provider starter/SDK resolution.
- Exercise independent API, worker and executor startup, combined-role rejection, credential validation at each applicable capability stage, and absence of role-owned beans where forbidden. Check that configuration errors omit credential values.
- In IntelliJ, verify Compose rejects missing or blank database credentials, PostgreSQL cold-start readiness, API-only Flyway migration and usable schema before dependent work. Run the complete Maven verification with real PostgreSQL via Testcontainers and verify a WireMock HTTP exchange.
- At the authorized provider milestone, verify tool round trips, structured output, usage, throttling, retry counts, timeouts and cancellation. Any opt-in live smoke requires authorization and synthetic free-tier input.

## Files modified and Git diff

| File | Change |
| --- | --- |
| [AGENTS.md](../../AGENTS.md) | Updated role, dependency, environment and Gemini rules. |
| [ERRATA.md](../../ERRATA.md) | Recorded E01–E05 approvals and pending verification, plus E29 and E31 M0 review. |
| [docs/decisions.md](../decisions.md) | Recorded the selected baseline, candidate pins, provider and approved directions. |
| [docs/progress.md](../progress.md) | Updated PRE-M0 status and outstanding acceptance gates. |
| [docs/handoffs/PRE-M0-FINAL.md](PRE-M0-FINAL.md) | Added the final decision handoff. |

All five task files are untracked. The index retains 10 pre-existing staged additions with 741 insertions. The tracked unstaged diff still contains only the pre-existing `.gitignore` and `pom.xml` changes, with 244 insertions and 177 deletions. This task made no application, POM, Compose or credential changes and did not stage, commit or push.

The original PDF was read through PDFBox text extraction and checked against the transcription for the relevant M0 and M11 requirements. The four supplied official sources were consulted. No Maven, Docker, application, integration or live model tests ran during finalization.

Both staged and tracked working-tree Git whitespace checks passed. A focused `git check-ignore --no-index` recheck matched all three role files. It returned exit 1 with zero matches for the three sanitized role examples and the three Wrapper paths checked.

## PRE-M0 acceptance recommendation

Accept the decision documentation. Keep M0 at **NOT_STARTED** until the developer explicitly authorizes it. Obtain the outstanding E02 and E31 decisions before implementing their affected startup behavior and require actual verification results before accepting M0.
