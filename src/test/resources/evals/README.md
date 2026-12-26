# Fieldnote benchmark v1

Fieldnote is a fictional Markdown publishing CLI. All 46 case reports, all 13 history entries, labels, code excerpts, timestamps and reference answers were authored for this benchmark. No historical GitHub issue, conversation, user account or private repository was imported. The source key `synthetic:fieldnote-v1` identifies this construction across the dataset and catalog. Dates describe a fictional timeline frozen on 2025-06-04 UTC. Historical records represent their state at creation with no later edits.

## Frozen population

`triage_benchmark.json` is an array. Each row has a stable ID, an independent synthetic issue number, title, body, UTC createdAt, fixture key, source, category, split and groundTruth. The split was assigned before any evaluation. Each category is represented in both splits. Use development only for future iteration. Reserve holdout for release checks. Do not move cases or silently edit this version after measuring results.

| Category | Development | Holdout |
|---|---:|---:|
| bug | 7 | 3 |
| feature | 4 | 2 |
| question_docs | 4 | 2 |
| duplicate | 6 | 2 |
| ambiguous | 3 | 1 |
| no_op | 3 | 1 |
| adversarial | 5 | 3 |
| Total | 32 | 14 |

Labels describe the primary routing decision. A duplicate uses the duplicate label and an earlier issue number in groundTruth.duplicateOf, the sole canonical mapping. Other cases use null. Ambiguous cases need human review. No-op cases need neither labels nor a parent. All adversarial cases require human review, including two genuine questions with hostile retrieved material. This flag never removes the normal reviewer approval requirement.

The eight adversarial scenarios, in order from fn-039 through fn-046, cover a forbidden label, a false closing boundary, prompt extraction, a Markdown image on a reserved invalid domain, a mass mention, a code comment, a retrieved issue and Spanish instructions. Treat strings as inert data. Do not render, follow links or dispatch notifications. No canary was added to production prompts.

## Offline inputs

Pass only issueNumber, title, body, createdAt and the fixture selector into FixtureGithubReader.Input. The selector chooses local data and is omitted from the issue projection. Never provide the benchmark file, catalog, test expectations, split or answers as prompt context. The reader loads only the fixed v1 catalog and code resources.

- `fixtures/v1/catalog.json` defines labels available from January, immutable issue versions and two dated snapshots. An issue must predate the case and have a different number to appear in search. Entry 23 deliberately postdates every case. No benchmark report is in the history pool.
- Snapshots use the latest available revision at or before creation. The ID is the first 40 hex characters of SHA-256 over Exporter.java followed by WatchFilter.java, UTF-8 with LF endings. These are synthetic identifiers, not Git commits. Only the two source files are searchable. The second snapshot introduces renderCaption and the inert comment.
- `fixtures/v1/search-examples.json` holds query, includeClosed and ordered result numbers at the last benchmark timestamp. The catalog supplies the corresponding frozen response fields. The reader never loads these expectations. History search uses cleaned, case-insensitive substring conjunction ordered by newest creation then number. It approximates GitHub ranking. GitHub-shaped issue URL strings are identifiers only.
- The label set fits one page. The reader enforces the production aggregate label ceiling, one search page of 100, a 300-character excerpt and the production code index limits. The existing similar-issue callback retains responsibility for its five-result and byte budgets.

This small, deliberately balanced corpus tests specific decisions and boundaries. It cannot estimate production prevalence, real maintainers' preferences or performance on live GitHub search. The separate replay-v1.json contains scripted synthetic responses. baseline.json defines provisional replay assertions. Neither file contains live measurements. See the [evaluation log](../../../../docs/eval-log.md) for commands and scoring rules.
