# Architecture

## 1. Who does what

| Component | Responsibility |
|---|---|
| Spring Boot | Webhook, GitHub App auth, RAG indexing, MCP server, job JWT, timeout + circuit breaker, comment posting, fallback pipeline |
| Python agent | LangGraph workflow, prompts, JSON validation, line grounding, LLM client (cache, retry, rate limit), stats |
| Postgres + pgvector | Code chunks and embeddings, review records |
| Redis | Cache / chunk-id bookkeeping |
| LLM (NVIDIA / Groq) | Reasoning inside the specialists and critic |
| LangSmith | Traces of every node and LLM call |

## 2. End-to-end flow

```mermaid
sequenceDiagram
    autonumber
    participant GH as GitHub
    participant SB as Spring Boot
    participant AG as Python agent
    participant LLM as LLM
    GH->>SB: POST /webhook/github (pull_request)
    SB->>SB: verify signature, reply 200 Accepted
    Note over SB: @Async from here (webhook is not blocked)
    SB->>SB: index changed files into pgvector
    SB->>SB: mint job JWT (15 min, 1 PR)
    SB->>AG: POST /review (job_id, repo, pr, JWT) + X-Request-Id
    AG->>SB: MCP: get PR diff (Bearer JWT)
    SB->>GH: fetch PR files (GitHub App token)
    SB-->>AG: compressed diff
    AG->>AG: parse diff, triage
    par security, bugs, conventions
        AG->>LLM: diff batch
        LLM-->>AG: JSON findings
    end
    AG->>SB: MCP: search_codebase (conventions only)
    SB-->>AG: similar code chunks
    AG->>AG: merge + dedupe
    AG->>SB: MCP: get_file_content (critic)
    AG->>LLM: verify findings
    AG-->>SB: findings, status, stats
    SB->>GH: post PR comment
```

If the agent times out or fails, Spring runs the old single-LLM pipeline and posts that instead.

## 3. LangGraph workflow

```mermaid
flowchart LR
    S((START)) --> F[fetch]
    F -- error --> X((END: failed))
    F --> T[triage]
    T --> SEC[security]
    T --> BUG[bugs]
    T --> CON[conventions]
    SEC --> M[merge]
    BUG --> M
    CON --> M
    M --> C[critic]
    C --> E((END))
```

- **State:** one shared `ReviewState`. A node returns only the fields it changed.
- **Reducers:** `findings`, `trace`, `stats` use list-concat (`operator.add`), so parallel specialists append instead of overwriting each other.
- **Conditional edges:** after `fetch`, an error ends the run with status `failed`. After `triage`, `_fan_out` returns the selected specialists.
- **Parallel mode** (`AGENT_PARALLEL=1`): selected specialists run in the same step; `merge` waits for all of them. **Sequential mode** (default): they run one after another. From node timings, parallel is about 1.5x faster (an estimate, not a separate run).
- `timed()` wraps every node to record wall time into `stats`.

## 4. Node reference

| Node | What it does | LLM? |
|---|---|---|
| fetch | MCP diff tool, then parse into `{path: patch}`. Error ends the run | no |
| triage | Rules on file paths and added lines choose specialists. Test files are never reviewed by conventions; scoring functions give test files 0 for bugs and security | no |
| security / bugs / conventions | Slice diff to token budget, call LLM, parse JSON (Pydantic, up to 2 retries), drop findings on lines the model never saw, max 8 per batch. Category is set by code | yes |
| conventions (extra) | Model may request `search_codebase`; our code runs it through MCP, then a second LLM call produces findings | yes |
| merge | One finding per file and line, most reliable first | no |
| critic | Re-reads the real file around each finding; marks `confirmed`, `uncertain`, or removes it with a quoted reason | yes |
| response | Status (`done` / `partial` / `failed`), warnings, findings, stats | no |

## 5. MCP and JWT

- Spring is the MCP **server** (streamable HTTP, `/mcp`); the agent is the MCP **client**.
- Read-only tools include `get_pr_diff`, `get_file_content`, `search_codebase`. <!-- VERIFY: 4th tool name; and whether the diff tool is get_pr_diff or get_full_pr_diff -->
- Per review, Spring mints an HS256 JWT: 15 minutes, claims `repo`, `pr`, `installation`, `sha`, `scope=mcp:read`. Every tool call is checked against it. A token cannot be used for another PR, and it is not refreshed: a new review gets a new token.
- The agent holds no GitHub credentials. Only Spring talks to GitHub.

## 6. RAG indexing (Spring side)

- Changed files are chunked and embedded, then stored in pgvector. Runs `@Async`, independent of the review.
- Chunk ids are content hashes, so unchanged chunks are not re-embedded.
- A Cuckoo filter (in memory) answers "have I seen this chunk id?" quickly; Postgres stays the source of truth.
- `search_codebase` embeds the query and returns the top matching chunks. Only the conventions specialist uses it.

## 7. Events

| Event | Handled? | What happens |
|---|---|---|
| GitHub `pull_request` + `opened` | Yes | Index files, run review, post comment |
| GitHub `pull_request` + `synchronize` | Yes | Same, for the new commit |
| Other `pull_request` actions (`reopened`, `closed`...) | Logged only | No review |
| Any other GitHub event | Ignored | `200 Event ignored` |
| Invalid signature | Rejected | `401` |

Inside the system (no message broker yet): the review and the indexing each run on an `@Async` thread pool (`reviewTaskExecutor`). The agent emits per-node `trace` and `stats`, and LangSmith records each node and LLM call.

## 8. Failure handling

| Failure | Behaviour |
|---|---|
| Diff cannot be fetched | `failed`, nothing reviewed |
| One specialist fails (quota, bad reply) | `partial`, with a warning; never reported as clean |
| Critic fails | Findings kept without verdict, warning added |
| Model returns invalid JSON | Error fed back to the model, up to 2 retries |
| Model cites a line it was not shown | Finding dropped |
| Rate limit / flaky API | Retry with backoff, sliding token window, on-disk cache |
| Agent slow or down | Timeout + circuit breaker, then single-LLM fallback |

## 9. Observability

Spring passes the job id as `X-Request-Id`; the agent logs it and attaches it to the LangSmith trace. Each response carries per-node calls, tokens, wall time and coverage.