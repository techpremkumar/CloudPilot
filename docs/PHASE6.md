# Phase 6 – Ollama multi-agent triage with function calling and RAG

Phase 6 adds the reasoning layer: specialised agents run against the local Ollama server, use read-only function
calling, retrieve operational knowledge from pgvector, return structured output, and always degrade to deterministic
rules when the model is unavailable or produces output that fails the evidence gate.

The most important property is that **the agent never becomes an approver**. It can investigate and propose; a human
converts the proposal into a recovery plan, and a different human must approve it.

## Architecture

```
                        ┌──────────────────────────────────────────────────────┐
   dashboard / REST     │  AgentController                                      │
   ───────────────────► │   POST /api/agents/incidents/{id}/triage              │
                        │   POST /api/agents/chat                               │
                        │   POST /api/agents/runs/{id}/request-approval         │
                        └───────────────┬──────────────────────────────────────┘
                                        │
                        ┌───────────────▼──────────────────────────────────────┐
                        │  AgentOrchestrator                                   │
                        │   • IncidentContext  (read-only snapshot)            │
                        │   • KnowledgeBase    (pgvector + keyword fallback)   │
                        │   • LlmGateway       (deadline, retry, tool budget)  │
                        │   • DeterministicTriage (baseline + fallback)        │
                        └───────┬───────────────────────┬──────────────────────┘
                                │                       │
                 ┌──────────────▼───────┐     ┌─────────▼──────────────────────┐
                 │ AgentTools (@Tool)   │     │ Ollama                         │
                 │ 6 read-only tools    │     │  llama3.2:3b (configurable)    │
                 │ no approve/execute   │     │  nomic-embed-text (768 dims)   │
                 └──────────┬───────────┘     └────────────────────────────────┘
                            │
                 ┌──────────▼───────────┐
                 │ PostgreSQL + pgvector│
                 │ agent_runs           │
                 │ knowledge_documents  │
                 └──────────────────────┘
```

### Two specialists

| Agent | Input | Model use | Tools | Fallback |
| --- | --- | --- | --- | --- |
| **Incident triage** | Immutable incident snapshot: facts, CPU summary, evidence, prior hypotheses, timeline, retrieved runbooks | Structured output (`TriageDraft`) with a summary, ranked hypotheses, an optional action proposal | None. The snapshot is complete, and removing the tool schema keeps a CPU-only model inside its deadline | `DeterministicTriage` (`rules-v1`) |
| **Chat** | User question plus optional incident snapshot and retrieved runbooks | Free text, at most six sentences | 6 read-only `@Tool` functions | Deterministic summary with the same evidence |

The triage agent is deliberately sandboxed: it cannot fetch arbitrary data, and every evidence id it cites must exist
in the snapshot. The chat agent exercises function calling. Both paths are bounded by `cloudpilot.agents.*`.

## Structured output and the evidence gate

`TriageDraft` is a compact contract: summary, up to two hypotheses (each with `evidenceIds`), an optional
`recommendedAction`/`targetId`, and a confidence. The server then:

1. Filters evidence ids to those that actually belong to the incident. A hypothesis with no valid citation is
   dropped; if every hypothesis is dropped, the deterministic report is returned instead.
2. Recomputes the action risk and only accepts `STOP_PROCESS` with a numeric pid or `REBOOT_INSTANCE` with the exact
   resource external id. Resolved incidents never keep an action.
3. Derives citations, next steps and `requiresHumanApproval=true` on the server.
4. Persists the validated report in `agent_runs` and writes `AGENT_TRIAGE_COMPLETED` to the audit chain.

This is why a hallucinated pid or metric cannot reach the recovery path: it fails validation before persistence.

## Retrieval (RAG)

* Four Markdown runbooks live on the classpath (`backend/src/main/resources/agent/knowledge/`): incident response,
  CPU saturation, recovery policy, post-incident review.
* `KnowledgeBase` embeds them with `nomic-embed-text` (768 dimensions) into the pgvector table
  `cloudpilot_knowledge` (HNSW, cosine distance) and stores the source URI in metadata.
* Search uses `SearchRequest` with a similarity threshold. If Ollama embeddings are unavailable, it falls back to a
  keyword score over the same files, so the feature degrades instead of failing.
* `POST /api/agents/knowledge/refresh` re-indexes (ADMIN only). Indexing also runs on startup when RAG is enabled.

## API

| Method | Path | Role | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/agents/incidents/{id}/triage` | `ENGINEER`, `ADMIN` | Run triage, persist the run, return the validated report. No plan is created. |
| `POST` | `/api/agents/chat` | any authenticated | Ask a question, optionally with `incidentId`. |
| `GET` | `/api/agents/runs?limit=20` | any authenticated | Recent runs with model, source and duration. |
| `POST` | `/api/agents/runs/{id}/request-approval` | `ENGINEER`, `ADMIN` | Human converts a triage proposal into an `AWAITING_APPROVAL` plan. Idempotent per run. |
| `GET` | `/api/agents/knowledge/search?q=...` | any authenticated | Retrieval diagnostics, including `vector: true/false`. |
| `POST` | `/api/agents/knowledge/refresh` | `ADMIN` | Re-embed the runbooks. |

MCP also exposes `agent_triage_incident` (ENGINEER/ADMIN) and `search_runbooks` (any authenticated), bringing the
server to 14 tools.

## Configuration

```yaml
spring:
  http.client:
    connect-timeout: 5s
    read-timeout: 115s        # a stalled generation is cancelled, not left running
  ai:
    ollama:
      base-url: ${OLLAMA_URL:http://localhost:11434}
      chat.options:
        model: ${OLLAMA_AGENT_MODEL:llama3.2:3b}
        temperature: 0.2
        num-ctx: 8192
        num-predict: 160      # output budget; ~80s at 2 tok/s on a CPU-only laptop
      embedding.options.model: ${OLLAMA_EMBED_MODEL:nomic-embed-text}
    vectorstore.pgvector:
      dimensions: 768
      index-type: HNSW
      distance-type: COSINE_DISTANCE
      table-name: cloudpilot_knowledge

cloudpilot.agents:
  llm-enabled: ${CLOUDPILOT_AGENTS_LLM:true}
  model: ${OLLAMA_AGENT_MODEL:llama3.2:3b}
  max-tool-calls: 3
  timeout-seconds: 120
  max-retries: 0
  history-limit: 100
  rag-enabled: ${CLOUDPILOT_AGENTS_RAG:true}
  rag-top-k: 4
```

The Postgres image is `pgvector/pgvector:pg16` so `CREATE EXTENSION vector` and the HNSW index are available in
development, tests and CI. Tests set `cloudpilot.agents.llm-enabled=false` and `rag-enabled=false`; they exercise the
deterministic and keyword paths without network access.

### Hardware reality

A 3B model on a CPU-only laptop generates roughly 2 tokens/second. That is enough for a bounded chat answer, but not
for a long structured report inside a synchronous HTTP request. Therefore:

* the prompt is trimmed (8 timeline entries, 300-char evidence payloads, 2 runbook snippets);
* the model output is capped (`num-predict: 160`) and the triage contract is compact;
* a timeout is final (`max-retries: 0`) and the HTTP read timeout cancels the stalled generation;
* on constrained hardware, set `OLLAMA_AGENT_MODEL=llama3.2:1b` for interactive demos.

The deterministic report is not a degraded placeholder: it cites the same evidence and is always available in under
a second. The model adds narrative and alternative hypotheses on top.

## Human approval bridge

```
agent triage ──► report (proposal only) ──► human clicks "Request human approval"
                                              │
                                              ▼
                                   recovery_plans AWAITING_APPROVAL
                                   requested_by = that human
                                              │
                                              ▼
                              a different APPROVER/ADMIN approves or rejects
```

`RecoveryService.proposeFromAgent` reuses the Phase 3 plan-hash, expiry, policy and separation-of-duties checks. The
plan's idempotency key is `agent-run:<id>`, so clicking twice cannot create two plans. Execution still runs through
the restricted operations provider and verification poll.

## Safety invariants

1. No agent tool can approve, reject or execute a recovery action.
2. Tool output and incident payloads are quoted as untrusted data in the prompt.
3. The tool-call budget is enforced by a wrapper; exceeding it aborts the model call and falls back.
4. Every citation is validated server-side; unknown ids are removed.
5. Resolved incidents cannot carry a proposed action.
6. All agent runs and approval requests are written to the hash-chained audit log.
7. The model can be disabled entirely (`CLOUDPILOT_AGENTS_LLM=false`) without losing triage, chat or retrieval
   keyword fallback.

## Verification

Automated (`cd backend && mvn -B verify`):

| Test class | Tests | Result |
| --- | --- | --- |
| `AgentIntegrationTest` | 9 | pass |
| `McpServerIntegrationTest` | 9 | pass |
| `SecurityIntegrationTest` | 11 | pass |
| `MigrationTest` | 2 | pass |
| `ArchitectureTest` | 1 | pass |
| `LocalOperationsTest` | 4 | pass |
| `HypothesesTest` | 1 | pass |
| **Total** | **37** | **0 failures, 0 errors, 0 skips** |

`AgentIntegrationTest` covers: grounded structured triage, viewer denial, unknown incident 404, deterministic chat,
blank-message validation, proposal → plan → different-human rejection, viewer denial on approval, keyword retrieval,
and run history.

Live against the running backend (Ollama `llama3.2:1b` for the interactive demo):

* pgvector retrieval returned `vector: true` for `cloudpilot://knowledge/recovery-policy`, with cosine scores.
* Triage run 7 completed in **60.5 s** with `source=ollama:llama3.2:1b`, `recommendedAction=STOP_PROCESS`,
  `targetId=16628`, `confidence=0.86`, and only evidence ids `5,12` that belong to the incident.
* The human bridge created plan 3 (`requested_by=admin@example.com`); the approver rejected it. Audit rows 55, 57,
  58 and 60 record the triage, proposal, request and rejection, and `GET /api/audit/verify` returned
  `valid:true, rowsChecked:65`.
* The dashboard path was exercised in Chromium: selecting incident #8 rendered the live report (`LLM ·
  LLAMA3.2:1B`, confidence 86%, evidence #12, proposal only), **Request human approval** created plan 4, and the
  approver rejected it. No console errors were reported.
* The Java MCP client connected and listed **14 tools**, 4 resources, 2 templates and 3 prompts.
* Chat exercised function calling (run 6: `source=ollama:llama3.2:1b`, `toolCalls=1`). With the 1B model, one run
  rendered the tool call as plain text; the guard now rejects that shape and returns the deterministic answer.

## Known limits

* The local model's quality and latency depend entirely on the host. The evidence gate, not the model, is the safety
  boundary.
* Chat history is stateless per request; the dashboard keeps the visible conversation, but the server does not.
* Embeddings are re-indexed on demand; there is no incremental document watcher.
* Cloud actions remain unverified because Phase 4 AWS verification is blocked on credentials/budget approval.
