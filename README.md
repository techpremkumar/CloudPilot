# CloudPilot (monitoring, AI triage, approval-gated recovery)

[![ci](https://github.com/techpremkumar/CloudPilot/actions/workflows/ci.yml/badge.svg)](https://github.com/techpremkumar/CloudPilot/actions/workflows/ci.yml)

## Prerequisites
Java 21, Maven, Docker. Ollama is optional: the agents fall back to deterministic rules without it. For the full
Phase 6 experience:

```bash
ollama pull llama3.2:3b        # or llama3.2:1b on a CPU-only laptop
ollama pull nomic-embed-text
```

## Run
```bash
cp .env.example .env        # edit passwords; set JWT_SECRET (openssl rand -base64 48)
docker compose up -d        # Postgres only (512 MB limit)
./scripts/run-dev.sh        # backend with -Xmx512m
curl localhost:8080/actuator/health
```

## Test (Docker must be running)
```bash
cd backend && mvn -B verify
```

## Phase 2 acceptance checks
1. `docker compose ps` shows postgres healthy.
2. `/actuator/health` returns status UP.
3. `mvn verify` passes, including MigrationTest (audit table rejects UPDATE/DELETE).
4. CI workflow is green on GitHub.
5. `terraform validate` passes; `terraform apply` creates the $1 budget alarm.

## Phase 3 acceptance checks
1. App refuses to start without a JWT_SECRET of 32+ characters.
2. Login returns a token; `/api/me` works with it and returns 401 without it.
3. A VIEWER gets 403 on `/api/admin/users` and `/api/audit`.
4. `SecurityIntegrationTest` passes (forged and expired tokens, lockout, audit tamper detection).
5. `GET /api/audit/verify` returns `valid: true`.
See `docs/PHASE3.md`.

## Phase 5 acceptance checks
1. `POST /mcp` rejects requests without a bearer token (401).
2. An MCP client lists 14 tools, 4 resources, 2 resource templates and 3 prompts.
3. `./scripts/mcp-demo.sh` calls `get_platform_overview`, `list_incidents`, `get_incident`, reads the runbook and
   verifies the audit chain against the running backend.
4. `ENGINEER` is denied `verify_audit_chain` and recovery approval; `AUDITOR`/`APPROVER`/`ADMIN` are allowed.
5. Approval through MCP still requires a separate human approver, `confirmed=true`, and passes the plan-hash,
   expiry and operations-policy checks.
See `docs/PHASE5.md`.

## Phase 6 acceptance checks
1. `POST /api/agents/incidents/{id}/triage` returns a structured report whose evidence ids all belong to the incident.
2. A VIEWER gets 403 on triage; ENGINEER/ADMIN can triage; any authenticated user can chat.
3. With Ollama off, triage and chat return a deterministic report/summary, and knowledge search uses keywords.
4. `POST /api/agents/runs/{id}/request-approval` creates an `AWAITING_APPROVAL` plan requested by that human; a
   different APPROVER/ADMIN must approve or reject it.
5. pgvector retrieval works (`vector: true`); the four classpath runbooks are indexed with `nomic-embed-text`.
6. `./scripts/mcp-demo.sh` lists 14 tools, including `agent_triage_incident` and `search_runbooks`.
See `docs/PHASE6.md`.

## MVP scope in this zip
Monitoring (local host or AWS), incidents, evidence store, evidence-gated investigation, Ollama multi-agent triage
with function calling and pgvector RAG, approval-based recovery with verification, immutable audit, JWT/RBAC, MCP
server + Java MCP client, single-page dashboard.
See `docs/RUN.md` for exact run steps.

Not included yet: cost intelligence, security intelligence, React/TypeScript UI, Kafka, Redis, Kubernetes.
"# CloudPilot" 
