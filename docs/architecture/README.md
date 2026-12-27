# Architecture

## System architecture

The API serves the reviewer workspace. The worker retrieves context and stages proposals. Only the enabled executor can apply approved changes.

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

[Editable Mermaid source](system-architecture.mmd)

## End-to-end issue triage sequence

Follow one eligible delivery through job creation, evidence retrieval, review and execution.

```mermaid
%%{init: {"theme":"base","themeVariables":{"background":"#ffffff","primaryColor":"#edf2fa","primaryTextColor":"#17365d","primaryBorderColor":"#31577f","lineColor":"#52657a","actorBkg":"#edf2fa","actorTextColor":"#17365d","noteBkgColor":"#fff4d8","noteTextColor":"#593d09"}}}%%
sequenceDiagram
    participant G as GitHub
    participant A as API / Thymeleaf
    participant D as PostgreSQL
    participant W as Worker
    participant M as Gemini
    actor R as Reviewer
    participant E as Executor
    G->>A: Signed issues.opened or issues.reopened webhook
    A->>A: Verify signature and event eligibility
    A->>D: Persist eligible delivery and enqueue job in one transaction
    D-->>A: Commit
    A-->>G: HTTP 202
    W->>D: Atomically claim due job with lease
    W->>G: Read issue, labels and repository context
    loop Within turn, time and exposure limits
        W->>D: Reserve model request
        W->>M: Send bounded prompt
        M-->>W: Answer or requested tool call
        W->>D: Reconcile request accounting
        opt Allowed tool call
            alt findSimilarIssues
                W->>G: Search repository issues
                G-->>W: Matching issue candidates
            else searchCode
                W->>W: Search local commit-pinned snapshot
            end
            W->>D: Journal tool result before next turn
        end
    end
    W->>W: Parse answer and validate evidence
    alt Invalid model content
        W->>W: Allow one tool-free repair if budget permits
        Note over W,M: Repair uses another bounded model request. Invalid repair routes to human triage.
    else Valid answer
        W->>W: Retain validated recommendation
    end
    W->>D: Stage proposal under live lease
    R->>A: Open proposal through OAuth reviewer session
    A->>G: Check current issue and label choices
    opt Reviewer edits and saves
        R->>A: Submit edited draft, label selection and revision
        A->>D: Save edits and increment revision, keeping proposal pending
        A-->>R: Redirect to updated proposal
    end
    alt Reviewer rejects
        R->>A: Submit revision and rejection reason
        A->>D: Record rejection
    else Reviewer approves
        R->>A: Submit selected actions and revision
        A->>D: Commit approval, manifest and action rows together
        E->>D: Claim approved action with lease
        E->>G: Recheck eligibility and dispatch approved change
        G-->>E: Response or uncertain outcome
        E->>D: Persist result or recovery state
    end
```

[Editable Mermaid source](issue-triage-sequence.mmd)

## Durable queue lifecycle

PostgreSQL records each job state. An unexpired lease and its current generation determine which worker can finish a claim.

```mermaid
%%{init: {"theme":"base","themeVariables":{"background":"#ffffff","primaryColor":"#edf2fa","primaryTextColor":"#17365d","primaryBorderColor":"#31577f","lineColor":"#52657a","actorBkg":"#edf2fa","actorTextColor":"#17365d","noteBkgColor":"#fff4d8","noteTextColor":"#593d09"}}}%%
flowchart LR
    P["PENDING"]:::db
    C["PROCESSING"]:::app
    R["RETRY_WAIT"]:::db
    S["SUCCEEDED"]:::db
    K["SKIPPED"]:::db
    D["DEAD_LETTER"]:::fail
    P -->|"Due: atomic claim"| C
    R -->|"Due: atomic reclaim"| C
    C -->|"Heartbeat renews live lease"| C
    C -->|"Finish under live lease"| S
    C -->|"Issue excluded"| K
    C -->|"Retryable failure: schedule backoff<br/>or expired lease with attempts left"| R
    C -->|"Fatal failure or exhausted attempts"| D
    P -->|"Recovery detects exhausted attempts"| D
    R -->|"Recovery detects exhausted attempts"| D
    N["Claim locks one eligible row with SKIP LOCKED and increments attempt_count and lease_version.<br/>Renewal and completion require the current version and an unexpired lease."]
    N -.- C
    classDef app fill:#17365d,color:#fff,stroke:#17365d
    classDef db fill:#def4f0,color:#094c49,stroke:#25776f
    classDef ai fill:#f0eafb,color:#47236a,stroke:#8055a0
    classDef human fill:#fff4d8,color:#593d09,stroke:#ae8137
    classDef fail fill:#fbe9e8,color:#732f32,stroke:#ac6567
```

[Editable Mermaid source](durable-queue-lifecycle.mmd)

## AI agent workflow

The worker journals tool results and accounts for each model request, including the optional repair turn.

```mermaid
%%{init: {"theme":"base","themeVariables":{"background":"#ffffff","primaryColor":"#edf2fa","primaryTextColor":"#17365d","primaryBorderColor":"#31577f","lineColor":"#52657a","actorBkg":"#edf2fa","actorTextColor":"#17365d","noteBkgColor":"#fff4d8","noteTextColor":"#593d09"}}}%%
flowchart TD
    I["Worker reads eligible issue and labels<br/>and acquires repository snapshot when available"]:::app
    I --> B["Start run and build bounded prompt<br/>Check lease, deadline, turns and estimated exposure"]:::app
    B --> M["Reserve request, call Gemini, reconcile usage<br/>At most six model turns including repair"]:::ai
    M --> Q{"Answer or tool request?"}
    Q -->|"One eligible tool call"| T["findSimilarIssues: repository issue search<br/>searchCode: commit-pinned local source<br/>Each tool at most once per run"]:::ai
    T --> J["Persist tool invocation and projected result"]:::db
    J -->|"Append tool response; recheck budget"| B
    Q -->|"Structured answer"| V["Parse and validate labels, citations and draft<br/>against allowed labels and observed evidence"]:::app
    V -->|"Valid result"| P["Stage proposal under current lease"]:::db
    V -->|"Invalid content"| X{"Repair still available?"}
    Q -->|"Invalid tool request"| X
    X -->|"Unused repair and remaining turn"| RM["Check limits, reserve request, call Gemini without tools<br/>Reconcile usage within the same six-turn cap"]:::ai
    RM --> RV{"Valid repaired answer?<br/>Reject tool calls and validate structured content"}
    RV -->|"Valid"| P
    RV -->|"Invalid"| F["Human triage fallback"]:::fail
    X -->|"No turn available"| F
    RM -->|"Non-integrity run limit"| F
    RM -->|"Transport or integrity failure"| ERR
    B -->|"Non-integrity run limit"| F
    F --> P
    M -->|"Transport or integrity failure"| ERR["Propagate classified failure to job handling"]:::fail
    P --> R["Reviewer inspects, edits, rejects or approves<br/>Approval binds actions for the executor"]:::human
    classDef app fill:#17365d,color:#fff,stroke:#17365d
    classDef db fill:#def4f0,color:#094c49,stroke:#25776f
    classDef ai fill:#f0eafb,color:#47236a,stroke:#8055a0
    classDef human fill:#fff4d8,color:#593d09,stroke:#ae8137
    classDef fail fill:#fbe9e8,color:#732f32,stroke:#ac6567
```

[Editable Mermaid source](ai-agent-workflow.mmd)
