# PR Reviewer

A GitHub App that reviews pull requests automatically. Specialist LLM agents (security, bugs, conventions) review the diff, a critic agent verifies each finding against the real source, and the result is posted as a PR comment.

![PR comment demo](docs/assets/pr-comment-demo.png)

## Architecture

```mermaid
flowchart LR
    GH["GitHub"] -- "pull_request webhook" --> W
    subgraph SB["pr-reviewer (Spring Boot, Java 21)"]
        W["Webhook + signature check"]
        O["Review orchestrator<br/>job JWT, timeout, circuit breaker"]
        IDX["RAG indexer (async)"]
        MCP["MCP server /mcp<br/>read-only tools"]
        FB["Fallback: single-LLM review"]
        W --> O
        W -. async .-> IDX
        O -. agent fails .-> FB
    end
    O -- "POST /review + job JWT" --> AG
    subgraph PY["pr-reviewer-agent (Python)"]
        AG["FastAPI + LangGraph<br/>fetch, triage, specialists, merge, critic"]
    end
    AG -- "MCP tool calls + JWT" --> MCP
    AG --> LLM["LLM: NVIDIA Nemotron / Groq"]
    MCP --> GH
    IDX --> PG[("Postgres + pgvector")]
    MCP --> PG
    O --- RD[("Redis")]
    O -- "PR comment" --> GH
```

**Spring Boot owns the system:** webhook, GitHub App auth, RAG index, the MCP server, resilience, posting comments.
**Python owns the reasoning:** LangGraph workflow, prompts, validation, LLM client.
The agent never holds GitHub credentials. It reads the repo only through read-only MCP tools, using a 15-minute JWT scoped to one PR.

## How a review runs

1. GitHub sends `pull_request` (`opened` / `synchronize`) to `POST /webhook/github`. Signature is verified, `200 Accepted` returns immediately.
2. In the background, changed files are chunked, embedded and indexed into pgvector.
3. Spring mints a job JWT and calls the agent: `POST /review`.
4. The agent runs a LangGraph: **fetch → triage → security / bugs / conventions → merge → critic**.
5. Findings come back as structured JSON with a status (`done`, `partial`, `failed`) and per-node stats.
6. Spring formats the result and posts it as a PR comment. If the agent fails, a single-LLM pipeline posts instead.

Details: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

## Results (baseline-v1)

Measured on 19 real pull requests, 59 findings, each labelled by hand as real / nitpick / false alarm. Critic and repo search were **off** in this run.

| Metric | Value |
|---|---|
| Precision, strict (real) | 49% |
| Precision, loose (real + nitpick) | 80% |
| False alarms | 20% (12 of 59) |
| Findings on lines the model never saw | 3.2% (2 of 63) |
| Avg time / tokens per PR | ~48 s / ~7.2K |

Method and limits: [docs/EVALUATION.md](docs/EVALUATION.md)

## Security model

- Webhooks verified with `X-Hub-Signature-256`.
- One HS256 JWT per review, 15 minutes, claims `repo`, `pr`, `installation`, `sha`, `scope=mcp:read`.
- All MCP tools are read-only. Only Spring posts comments.
- Secrets live in `.env` and `secrets/`, outside git.

## Tech stack

Java 21, Spring Boot 3.3, Spring AI (MCP server, pgvector), PostgreSQL + pgvector, Redis, Resilience4j, Docker Compose.
Agent: Python, FastAPI, LangGraph, LangChain, LangSmith (tracing), uv.

## Quick start

```bash
git clone https://github.com/vidhanshu37/pr-reviewer
git clone https://github.com/vidhanshu37/pr-reviewer-agent   # next to pr-reviewer
cd pr-reviewer
# create .env, add secrets/github-app.pem (see docs/SETUP.md)
docker compose up --build
```

## Docs

| | |
|---|---|
| [ARCHITECTURE](docs/ARCHITECTURE.md) | End-to-end flow, LangGraph, MCP, events, failure handling |
| [DESIGN_DECISIONS](docs/DESIGN_DECISIONS.md) | Why each choice was made |
| [EVALUATION](docs/EVALUATION.md) | Numbers, method, limits |
| [SETUP](docs/SETUP.md) | GitHub App, keys, ngrok |

## Status and limitations

- Runs end to end on real PRs in Docker on a laptop. Not deployed yet.
- Evaluation is a baseline: my own PRs, one labeller, one run. Recall and the critic's effect are not measured yet.
- Prompt-injection defense is structural only (read-only tools, scoped token); not tested.
- The agent call is synchronous; no job queue yet.
- Free-tier LLM providers have rate limits, and reviewed code is sent to the chosen provider.

Agent service: [pr-reviewer-agent](https://github.com/vidhanshu37/pr-reviewer-agent) · Dashboard: separate repo, in progress.