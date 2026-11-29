# PRE-M0 handoff

## 1. Objective

Prepare repository governance and document the V3 build guide, architectural inconsistencies and dependency compatibility for technical review. This handoff covers PRE-M0.

## 2. Environment verification

| Check | Observed result |
| --- | --- |
| Working directory | `C:\Users\asus\Desktop\Language\Java\GithubTriage` |
| Git | Initialized work tree on unborn `main`; `HEAD` resolves to no commit |
| Remote | `origin` points to `https://github.com/akshayy-ch/GitHub-Issue-Triage-Agent.git`; inspected locally with userinfo and query omitted |
| Initial status | Ten staged additions including `.gitignore`, Wrapper files, Compose, POM and application scaffold. `pom.xml` also had unstaged developer changes. The guide PDF was untracked. |
| Shell Java and Javac | Oracle Java and Javac 25.0.1 on PATH |
| Installed Temurin | Explicit `java.exe` and `javac.exe` in `%USERPROFILE%\.jdks\temurin-21.0.13.1\bin` both reported 21.0.13.1 |
| JAVA_HOME | Unset in the current PowerShell session |
| Maven | No global `mvn` resolved, as intended. Staged Wrapper 3.3.4 pins Maven 3.10.2. Wrapper execution was outside this task. |
| Docker | `docker version` and `docker compose version` returned command-not-found. No matching Docker service was listed. Engine and Compose could not be verified. |
| Build guide | [Readable PDF](GitHub_Issue-Triage_Agent_Build_Guide_v3.pdf) under `docs/handoffs/`, 46 pages |

## 3. Guide extraction results

Apache PDFBox 3.0.5 ran from a temporary standalone JAR after a network approval. The Markdown uses position-sorted embedded text and font analysis to preserve source examples, per-page anchors and headings. All 46 pages were rendered to temporary PNGs. Pages 6, 14, 25 and 44 were visually spot-checked, covering code, tables and the master checklist. The page-by-page comparison matched normalized source text after documented Markdown formatting, and found 13 milestone exit gates and 13 master checklist items. Table wraps can interleave cells in this layout transcription. Use the original PDF for exact cell boundaries, typography or indentation. [Searchable guide](../build-guide.md)

SHA-256 before and after extraction matched `03D95D4E75B8767E10510A89D3E481096A80A5A2B1C340D6637BB977B7BA2D66`.

## 4. Files created

- [AGENTS.md](../../AGENTS.md)
- [ERRATA.md](../../ERRATA.md)
- [docs/build-guide.md](../build-guide.md)
- [docs/decisions.md](../decisions.md)
- [docs/progress.md](../progress.md)
- [docs/handoffs/PRE-M0.md](PRE-M0.md)

## 5. Files modified

- [.gitignore](../../.gitignore) gained environment, secret, local override, volume, temporary and output exclusions, plus exceptions for sanitized examples and the Wrapper. Its staged copy remained intact.

## 6. Verified errata

Static review verified E01–E02, E04, E06–E30 and additional findings E31–E33. These cover documented contradictions, missing invariants and acceptance gaps. The verification is against the guide text. Runtime reproduction and implementation acceptance tests are future milestone work. [Full errata](../../ERRATA.md)

## 7. Unresolved errata

E03 is PROPOSED because actual starter activation depends on the selected dependencies and configuration. E05 is NEEDS_CLARIFICATION because the release line, support and provider choices are unsettled. All findings marked VERIFIED also have proposed corrections awaiting technical review and developer authorization. No entry is APPROVED. [Full errata](../../ERRATA.md)

## 8. Proposed architectural decisions

For M0, review the single-role local launch procedure, role-specific required and forbidden credentials, starter activation, explicit database credentials, readiness and exact release pins. Before later affected work, review the queue attempt and lease invariants, hard agent limits and budget accounting, staging order, human approval integrity and external write reconciliation. The ADRs distinguish guide choices, developer requirements and unapproved proposals. [Decision register](../decisions.md)

## 9. Dependency compatibility findings

The documentation-backed candidate is Boot 3.5.15, Spring AI 1.1.8, Maven 3.10.2 via the existing Wrapper 3.3.4, Flyway 11.7.2 with the PostgreSQL module, PostgreSQL 16.16, Testcontainers 1.21.4 and WireMock standalone 3.13.2. Spring AI upstream paired its release with that exact Boot version, and the Boot BOM supplies the Flyway and Testcontainers versions. The Boot minor change from V3, support posture, provider and runtime compatibility require approval or verification. [Version evidence and limitations](../decisions.md#dependency-compatibility-candidate)

## 10. Security considerations

Secret checks used representative filenames. Credential values, environment files and GitHub tokens were outside inspection. The guide transcription includes the source’s illustrative development defaults, which are flagged in E04. Git ignore rules apply to untracked files and can be overridden by force-add. The approved-workflow boundary and human gate are part of repository governance. External GitHub writes have residual duplication risk under ambiguous outcomes.

## 11. Commands executed

- Environment and repository inspection through `Get-Location`, `Get-ChildItem`, `Get-Command`, `Get-Service`, `where.exe`, `rg`, `git rev-parse`, `git branch`, sanitized `git remote get-url`, `git status`, `git ls-files --stage`, `git diff`, and `git hash-object --no-filters pom.xml`.
- Shell and explicit Temurin `java -version`, `javac -version`, JAVA_HOME inspection, `docker version`, and `docker compose version`.
- `Get-FileHash` on the original guide. Checked for available PDF tools, downloaded standalone PDFBox to the temporary directory using `Invoke-WebRequest`, and ran `java -jar ... export:text` and `render`. A temporary Java extractor using PDFBox classified embedded fonts. Python normalized and compared Markdown against the extracted text.
- `git check-ignore --no-index` for positive and negative cases, `git diff --check -- .gitignore`, and final file, Markdown and Git checks.
- Official dependency documents and GitHub REST guidance retrieved through documentation search and web lookup.

## 12. Actual verification results

- Positive ignore checks matched 12 representative paths, covering all process roles, nested environment paths, credentials, private keys, a Compose override and a local database volume.
- Negative ignore checks returned exit 1 with no matches for eight sanitized example and Maven Wrapper paths.
- Git whitespace check passed for the PRE-M0 tracked diff. Git reported its normal LF-to-CRLF normalization warning.
- PDF extraction matched all 46 pages after normalization. All 13 implementation milestone headings and exit gates are present, and Appendix B has 13 checklist entries.
- Repo documentation checks cover E01–E33, milestone status fields and deliverable presence. Application and integration tests were outside PRE-M0 and did not run.

## 13. Acceptance checklist

- [x] Original PDF checksum unchanged and extraction limitations described.
- [x] All requested governance, guide, errata, ADR, progress and handoff files exist.
- [x] All preliminary errata investigated and unresolved decisions explicitly tracked.
- [x] Exact dependency candidates and evidence limits documented.
- [x] No credential values from the machine were inspected or exposed.
- [x] No application code, POM, migrations or Compose services were generated or edited by PRE-M0.
- [x] M0–M12 remain NOT_STARTED. No commit or push occurred.
- [ ] Technical lead acceptance and developer authorization for M0.

## 14. Deviations from instructions

The PDF was processed with portable PDFBox because Poppler and the listed Python PDF libraries were unavailable. The guide’s multi-column table layout is approximate. The progress tracker uses pending placeholders for future handoffs so its links point only to existing files. Docker checks could not run because the CLI was unavailable.

## 15. Assumptions

V3 physical page indices match the printed page numbers. The roadmap’s M11 “all” dependency refers to the preceding non-optional milestones. Staged scaffold content was treated as pre-existing developer work.

## 16. Known limitations and blockers

PowerShell currently resolves Java 25 and has no JAVA_HOME. Docker and Compose availability is unresolved. Maven Wrapper and the dependency graph were not exercised. The Boot/Spring AI version and support decision and M0 role policy remain open. Page rendering was spot-checked rather than visually audited line by line.

## 17. Git diff summary

PRE-M0 adds six untracked files and 67 lines to the unstaged `.gitignore` diff. The ten initial staged entries remain staged with the same index object IDs. The pre-existing unstaged POM has the same raw Git object hash, `f2b5fc5848b1e59848088d0466178fdb3607b87a`. The source PDF is still untracked and byte-identical. `main` remains unborn.

## 18. Recommended next steps

1. Technical lead reviews source fidelity, E01–E05 and the candidate dependency and support policy.
2. Developer confirms the M0 role and credential contract, local readiness approach and treatment of the pre-existing scaffold.
3. After authorization, validate the Java 21 and Docker environment and test the approved dependency stack through the Wrapper.

## 19. Final status

**PRE-M0 — UNDER_REVIEW.** Technical lead acceptance and explicit developer authorization are pending. M0–M12 remain **NOT_STARTED**.
