# Phase 5 – MCP client and server

CloudPilot exposes its infrastructure services through a **Java MCP server** and ships a **Java MCP client** that
discovers and invokes them. The acceptance path is real: a client logs in, opens an MCP connection, lists the tool
schemas, calls a tool over Streamable HTTP, and the server validates the bearer token, enforces RBAC and returns a
validated response.

## Architecture

```
┌──────────────────────────┐        HTTPS / Streamable HTTP         ┌──────────────────────────────┐
│  MCP client              │  POST /mcp                             │  CloudPilot backend          │
│  (mcp-client, Java)      │  Authorization: Bearer <CloudPilot JWT>│                              │
│  - login via REST        │ ─────────────────────────────────────► │  Spring Security (JWT/RBAC)  │
│  - initialize            │ ◄───────────────────────────────────── │  MCP stateless transport     │
│  - tools/list            │        JSON-RPC 2.0                    │  @McpTool / @McpResource /   │
│  - tools/call            │                                        │  @McpPrompt                  │
│  - resources/read        │                                        │  McpQueryService             │
│  - prompts/get           │                                        │  InvestigationService        │
└──────────────────────────┘                                        │  RecoveryService / Audit     │
                                                                    └──────────────────────────────┘
```

### Why stateless Streamable HTTP

* The endpoint is `POST /mcp`; every call is an ordinary HTTP request that passes through the existing Spring
  Security filter chain. This is why the JWT subject and roles are available to every tool and why a second
  authentication scheme was not needed.
* No session id and no server-side conversation state: the server can be scaled horizontally and a client can
  reconnect without replaying a handshake.
* SSE is intentionally not enabled. A stateless request/response surface is sufficient for tools, resources and
  prompts and keeps the security model simple. The starter still supports `STREAMABLE`/SSE if a later phase needs
  server-initiated messages.

## Server surface

Configuration (`backend/src/main/resources/application.yml`):

```yaml
spring.ai.mcp.server:
  protocol: STATELESS
  type: SYNC
  name: cloudpilot
  version: 0.1.0
  streamable-http.mcp-endpoint: /mcp
```

### Tools

| Tool | Mutating | Required role | What it does |
| --- | --- | --- | --- |
| `get_platform_overview` | no | any authenticated | Counts resources, open incidents, pending approvals, audit rows; newest metric timestamp. |
| `list_resources` | no | any authenticated | Resource inventory. |
| `get_metrics` | no | any authenticated | Stored time series for one resource/metric; metric names are whitelisted. |
| `list_incidents` | no | any authenticated | Incidents, newest first, optional status filter (whitelisted). |
| `get_incident` | no | any authenticated | Incident + timeline + immutable evidence (with SHA-256) + report revisions. |
| `agent_triage_incident` | yes | `ENGINEER`, `ADMIN` | Phase 6 multi-agent triage: retrieval + structured report + optional action proposal. Never approves or executes. |
| `search_runbooks` | no | any authenticated | Phase 6 pgvector search over the operational knowledge base, with keyword fallback. |
| `investigate_incident` | yes | `ENGINEER`, `ADMIN` | Runs evidence collection, rule-based hypotheses and report persistence. Never executes recovery. |
| `list_recovery_plans` | no | any authenticated | Plans with approval/execution status. |
| `get_recovery_plan` | no | any authenticated | Plan + approval decisions + execution/verification result. |
| `approve_recovery_plan` | destructive | `APPROVER`, `ADMIN` | Approves **and** executes through the restricted operations provider, then verifies. Requires `confirmed=true`. |
| `reject_recovery_plan` | yes | `APPROVER`, `ADMIN` | Rejects a plan awaiting approval. Requires `confirmed=true`. |
| `get_audit_log` | no | `AUDITOR`, `ADMIN` | Newest audit-chain rows. |
| `verify_audit_chain` | no | `AUDITOR`, `ADMIN` | Recomputes the full hash chain. |

Mutating tools write `MCP_TOOL_INVOKED` to the audit chain with the caller's JWT subject. Approval still goes
through `RecoveryService`, which re-validates the plan hash, expiry, requester/approver separation and operations
policy. The agent can propose; it cannot approve on a user's behalf.

### Resources

| URI | Description |
| --- | --- |
| `cloudpilot://runbooks/incident-response` | Evidence-first incident response runbook (`text/markdown`). |
| `cloudpilot://policies/recovery` | Recovery guardrails (`text/markdown`). |
| `cloudpilot://resources` | Resource inventory (`application/json`). |
| `cloudpilot://incidents/{id}` | Incident, timeline, evidence and reports (`application/json`). |
| `cloudpilot://recovery-plans/{id}` | Plan, approvals and execution (`application/json`). |
| `cloudpilot://audit/chain-status` | Full chain verification; requires `AUDITOR`/`ADMIN`. |

### Prompts

| Prompt | Arguments | Purpose |
| --- | --- | --- |
| `triage_incident` | `incidentId` | Evidence-first triage instructions that forbid self-approval. |
| `recovery_review` | `planId` | Change-board style review that must stop before approval. |
| `post_incident_review` | `incidentId` | Blameless review grounded in the event timeline. |

## Client

`mcp-client/` is a Spring Boot command-line application using the official MCP Java SDK (`0.18.3`, the version
pinned by Spring AI 1.1.8).

```bash
cd cloudpilot
./scripts/mcp-demo.sh                    # discovery + overview + incidents + runbook + audit verification
./scripts/mcp-demo.sh list               # tools/resources/prompts only
./scripts/mcp-demo.sh call list_incidents '{"limit":3}'
./scripts/mcp-demo.sh resource cloudpilot://runbooks/incident-response
./scripts/mcp-demo.sh prompt triage_incident '{"incidentId":"1"}'
```

Environment:

| Variable | Meaning |
| --- | --- |
| `CLOUDPILOT_URL` | Base URL, default `http://localhost:8080`. |
| `CLOUDPILOT_EMAIL` / `CLOUDPILOT_PASSWORD` | Used to obtain a JWT from `/api/auth/login`. |
| `CLOUDPILOT_TOKEN` | Optional pre-issued JWT; skips login. |

The client never decides permissions. It calls `tools/call`; the server returns `isError: true` with a safe message
when the caller's role is insufficient.

## Acceptance evidence

Run the backend (`./scripts/run-dev.sh`) and then:

```bash
./scripts/mcp-demo.sh
```

Expected: connection to `cloudpilot 0.1.0`, 12 tools, 4 resources + 2 templates, 3 prompts, a JSON platform
overview, incidents, incident detail, the runbook text and a valid audit chain.

Automated proof: `backend/src/test/java/dev/cloudpilot/McpServerIntegrationTest.java` starts the real application
and MCP endpoint on Testcontainers Postgres and asserts:

1. `initialize` without a token is rejected with 401.
2. `initialize` returns `serverInfo.name = cloudpilot`.
3. `tools/list` exposes monitoring, investigation, recovery and audit tools.
4. A `VIEWER` can call a read tool.
5. `ENGINEER` cannot verify the audit chain; `AUDITOR` can and gets `valid:true`.
6. `ENGINEER` cannot reject a recovery plan; `APPROVER` can, and the database state changes to `REJECTED`.
7. An approval decision without `confirmed=true` is refused and the plan stays `AWAITING_APPROVAL`.
8. `resources/list` + `resources/read` return the runbook and a real incident detail.
9. `prompts/list` + `prompts/get` return a triage prompt that explicitly forbids self-approval.

## Verified run (2026-12-06)

Against the live backend at `http://localhost:8080` with the bootstrap admin:

```text
Connected to cloudpilot 0.1.0 (protocol 2025-11-25)
Tools (12) / Resources (4) / Prompts (3)
get_platform_overview -> {"provider":"local","resources":1,"openIncidents":0,
                          "awaitingApprovals":0,"auditEvents":27,...}
list_incidents         -> incidents #1 and #3, both RESOLVED
get_incident 3         -> timeline, evidence ids 3/4 with SHA-256, report revision 1
verify_audit_chain     -> {"valid":true,"rowsChecked":27,"brokenAtId":null}
```

RBAC denial against the live endpoint, using the `approver@example.com` account (APPROVER + ENGINEER):

```text
TOOL ERROR: Permission denied: this tool requires one of the roles AUDITOR, ADMIN
            (caller has [APPROVER, ENGINEER])
```

Full backend verification after the change: `mvn -B verify` → **28 tests, 0 failures, 0 errors, 0 skips,
BUILD SUCCESS**.

## Limitations / next steps

* Only the stateless transport is enabled. Add `STREAMABLE` (SSE) when the server needs to push notifications.
* The client connects to one server at a time. Multiple-server aggregation belongs with the Phase 6 orchestrator.
* Tool results are JSON text. Structured output schemas can be added per tool when the agent engine consumes them.
* MCP calls are audited for mutations only; high-volume read auditing is deliberately excluded.
