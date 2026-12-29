# Design decisions

| Decision | Why | Trade-off |
|---|---|---|
| Spring Boot + Python split | Auth, persistence and resilience already solid in Spring; LangGraph/LangChain are strongest in Python | Two services, one network hop |
| MCP for agent data access | Agent gets only read-only tools and a 15-min token scoped to one PR; no GitHub credentials | Each tool call opens a new session (extra HTTP requests) |
| LangGraph | Conditional exit, parallel fan-out, shared state, per-node tracing | Overkill for a purely linear flow |
| Rule-based triage | Zero tokens, deterministic, testable | Hand-written regex rules can miss or over-trigger |
| Specialists instead of one prompt | Focused prompts, parallel, per-category stats | More LLM calls |
| Line grounding | Findings must point at lines the PR added; drops hallucinated locations | Can also drop a valid finding |
| Critic pass | Second look at real file content | Extra call; effect not measured yet |
| Fail visible (`partial`) | A failed specialist is never shown as a clean review | Noisier comments |
| Fallback single-LLM pipeline | A PR always gets some review | Two code paths to maintain |
| Content-hash chunk ids + Cuckoo filter | Skip re-embedding unchanged chunks | Filter is in-process memory; a HashSet would also work at this scale |