# CloudPilot — Baseline & Gap Analysis

Date: 2026-12-06
Scope: existing foundation plus the requested master roadmap.
The master roadmap was truncated at **“Phase 7 –”**; Phase 7 and later are not assessed here.

## Verdict

- **Phase 2 — locally green, with one process gap:** all runnable checks pass, but GitHub Actions has never executed because `cloudpilot/` is untracked inside an unrelated portfolio repository.
- **Phase 3 — implemented and tested**, with one scope question: there is no public self-registration endpoint (only ADMIN-created users plus the bootstrap admin).
- **Phase 4 — partial:** EC2/CloudWatch read paths and guarded reboot exist, but AWS was not called. IAM-role auth, CloudTrail/S3, retries/rate limiting, and real-environment verification are missing.
- **Phase 5 — implemented and verified (2026-12-06):** Java MCP server over stateless Streamable HTTP plus a Java MCP client; 14 tools, 4 resources, 2 resource templates and 3 prompts with JWT/RBAC checks. See `docs/PHASE5.md`.
- **Phase 6 — implemented and verified (2026-12-06):** Spring AI 1.1.8 multi-agent engine with read-only function calling, a compact structured-output contract, a validated evidence gate, pgvector RAG over four runbooks, deterministic fallback, and a human-only approval bridge. 37 automated tests pass. See `docs/PHASE6.md`.
- **React/TypeScript/Tailwind/Recharts frontend — not implemented:** the current UI is a single static HTML/CSS/JS dashboard, now including an AI-agent panel.

## Environment used

| Component | Version / state |
|---|---|
| Java | 21.0.13 (Temurin) |
| Maven | 3.9.16 |
| Spring Boot | 3.5.16 |
| PostgreSQL | 16.16 in Docker, `cloudpilot-postgres`, healthy, host port 55432 |
| Docker | 29.6.2 |
| Docker Compose | v5.3.1 |
| Node | 24.15.0 |
| Terraform | not installed on host; validated via Docker `hashicorp/terraform:1.9` |
| Ollama | installed; `llama3.2:3b`, `llama3.2:1b`, `nomic-embed-text`, `deepseek-r1:7b` |
| pgvector | `pgvector/pgvector:pg16`, extension `vector`, table `cloudpilot_knowledge` (HNSW, 768 dims) |

## Phase 2 — Foundation validation

| Acceptance check | Result | Evidence |
|---|---|---|
| Maven configuration | **PASS** | `mvn -B verify` resolved Boot 3.5.16 and AWS SDK 2.60.0 |
| PostgreSQL / Compose | **PASS** | Container healthy; `127.0.0.1:55432->5432/tcp` |
| Flyway migrations | **PASS** | V1 + V2 applied; `MigrationTest` 2/2 |
| Append-only audit | **PASS** | DB trigger blocks UPDATE/DELETE; `GET /api/audit/verify` returned `valid: true` |
| Application health | **PASS** | `/actuator/health` → `UP` |
| Integration tests | **PASS** | 37 tests after Phase 6, 0 failures, 0 errors, 0 skips |
| Terraform validate | **PASS** | `terraform init -backend=false` + `terraform validate` in Docker; provider `hashicorp/aws 5.100.0`; `terraform/.terraform.lock.hcl` created |
| GitHub Actions | **UNVERIFIED** | Workflow syntax passes `actionlint`, but `cloudpilot/` has no `.git`; the parent repo is a portfolio site and the folder is untracked, so CI has never run |

Test breakdown: `LocalOperationsTest` 4, `HypothesesTest` 1, `MigrationTest` 2, `SecurityIntegrationTest` 11,
`McpServerIntegrationTest` 9, `AgentIntegrationTest` 9, `ArchitectureTest` 1.

## Phase 3 — Authentication and security

Implemented:

- JWT HS256, 15-minute access tokens, roles claim mapped to `ROLE_*`.
- BCrypt cost 12; minimum password length 12.
- Login lockout after 5 failures in 15 minutes.
- RBAC: `ADMIN`, `APPROVER`, `AUDITOR`, `ENGINEER`, `VIEWER`.
- Admin-only user creation at `POST /api/admin/users`.
- Append-only, hash-chained audit log with advisory-lock serialization.
- `GET /api/audit` and `GET /api/audit/verify` restricted to `AUDITOR`/`ADMIN`.

Tested abuse cases: missing token, forged signature, expired token, viewer privilege escalation, weak password, unknown role, brute-force lockout, audit tampering detection.

Gap to confirm: “registration” currently means ADMIN-created accounts, not public sign-up.

## Phase 4 — AWS integration

Present:

- AWS SDK v2 `ec2` and `cloudwatch` dependencies.
- `AwsCloudProvider`: EC2 instance discovery and CloudWatch `CPUUtilization`.
- `AwsOperations`: reboot only, with `cloudpilot:managed=true`, non-prod, running-state guards.
- Separate operator profile for write actions.

Missing:

- IAM role-based credentials (currently default chain / named profile).
- CloudTrail, S3, and IAM integrations.
- Explicit retry policy, rate limiting, throttling handling, and typed AWS error mapping.
- Real AWS verification. **No AWS API calls were made.**

## Phase 5 — MCP

Implemented and verified on 2026-12-06:

- Java MCP server (`spring-ai-starter-mcp-server-webmvc` 1.1.8, MCP SDK 0.18.3) at `POST /mcp`, stateless
  Streamable HTTP, authenticated by the existing CloudPilot JWT.
- 14 tools (including the Phase 6 `agent_triage_incident` and `search_runbooks`), 4 resources, 2 resource templates,
  3 prompts. Mutating tools re-check RBAC and write to the audit chain.
- Java MCP client (`mcp-client/`) logs in, discovers schemas, invokes tools, reads resources and fetches prompts.
- Verified live: client connected to `cloudpilot 0.1.0`; `verify_audit_chain` returned `valid:true` with 27 rows; an
  APPROVER/ENGINEER token was denied the AUDITOR-only tool with a role message.
- Automated: `McpServerIntegrationTest` 9/9 covers unauthenticated access, discovery, RBAC denial, approval
  confirmation, resources and prompts.

Details: `docs/PHASE5.md`.

## Phase 6 — AI agent engine

Implemented and verified on 2026-12-06:

- Spring AI 1.1.8 `ChatClient` against Ollama (`llama3.2:3b` default, `llama3.2:1b` for constrained hardware).
- Triage agent: immutable incident snapshot, compact structured output, server-side evidence validation, no tools.
- Chat agent: six read-only `@Tool` functions, bounded tool calls, RAG context, deterministic fallback.
- pgvector RAG (`nomic-embed-text`, 768 dims, HNSW cosine) over four classpath runbooks with keyword fallback.
- `agent_runs` history, audit events, and `POST /api/agents/runs/{id}/request-approval` for the human bridge.
- Live evidence: Ollama triage in 60.5 s with `STOP_PROCESS` on pid 16628 and evidence ids 5/12; plan 3 requested by
  admin and rejected by the approver; audit chain valid across 65 rows.
- Automated: `AgentIntegrationTest` 9/9; full suite 37/37.

Remaining Phase 6 scope: dedicated cost and security agents (the master prompt's full agent list) and per-agent
history beyond the shared `agent_runs` table. These depend on Phase 7+ text and the AWS/cost data that is still
blocked.

## Cross-cutting gaps vs the requested stack

| Area | Status |
|---|---|
| React + TypeScript + Tailwind + Recharts | Not present; static HTML dashboard only |
| Spring AI | Present for the MCP server only (Spring AI 1.1.8); no chat model, agent engine, tools or RAG yet |
| Redis | Not present |
| Apache Kafka | Not present |
| pgvector / RAG | Not present |
| Prometheus / Grafana / OpenTelemetry | Only Actuator; no dashboards or tracing |
| Kubernetes manifests | Not present; Docker Compose runs PostgreSQL only |
| Terraform scope | Only a $1 AWS Budget alarm; no EC2/IAM/S3/CloudTrail resources |
| CI/CD | Backend + Terraform validation workflow exists; never executed |

## Blockers and decisions needed

1. **Phase 7+ content** — the prompt is truncated; paste the remainder before a full roadmap is finalized.
2. **Repository/CI** — CloudPilot needs its own GitHub repository (or a committed home in a repo with Actions) before “CI is green” can be claimed.
3. **AWS authorisation** — Phase 4 acceptance requires an authorised AWS environment and a cost ceiling. No AWS work should start without explicit approval.
4. **Registration semantics** — public sign-up vs ADMIN-created accounts.
5. **Milestone order** — the master prompt orders Phase 4 before Phase 5, but Phase 5 (MCP) is zero-cost and can proceed while AWS access is unavailable.

## Recommended next sequence

1. Close Phase 2/3 formally: create the CloudPilot repository, commit the baseline, run CI, and confirm the registration requirement.
2. Phase 6 agents: Spring AI + Ollama, tool-backed agents, structured outputs, execution limits, and approval integration. Reuse the Phase 5 MCP tools as the agent tool surface.
3. Phase 4 AWS: sandbox-only, budget-guarded, with IAM roles and CloudTrail/S3.
4. React/TypeScript dashboard, then Redis/Kafka/pgvector/observability/Kubernetes only where justified.

Phase 5 is complete; its `McpServerIntegrationTest` adds 9 tests (28 total) and the Java client is verified end to end.
