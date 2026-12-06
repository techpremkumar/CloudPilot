# How to run CloudPilot (zero cost)

## 0. Prerequisites (all free)
- Java 21, Maven 3.9+, Docker Desktop (or Docker Engine)
- Ollama: https://ollama.com (optional but recommended), then:
  ```bash
  ollama pull llama3.2:3b          # agent model
  ollama pull nomic-embed-text     # 768-dim embeddings for pgvector
  ```
  On a CPU-only laptop, `ollama pull llama3.2:1b` and `OLLAMA_AGENT_MODEL=llama3.2:1b` are noticeably faster. The
  agents fall back to deterministic rules when the model is off or too slow.
- For the CPU demo: `stress-ng` (`sudo apt install stress-ng` or `brew install stress-ng`), on Linux, macOS or WSL2

## 1. Configure
```bash
cp .env.example .env
# edit .env: set POSTGRES_PASSWORD, JWT_SECRET (openssl rand -base64 48), BOOTSTRAP_ADMIN_PASSWORD (12+ chars)
```
Before building, check that the versions in `backend/pom.xml` are current: Spring Boot (3.x line) and
`aws.sdk.version`. Use https://start.spring.io and the AWS SDK release page.

## 2. Start
```bash
docker compose up -d                 # Postgres only
./scripts/run-dev.sh                 # backend on http://localhost:8080
```
Open http://localhost:8080 and sign in as the bootstrap admin (email and password from `.env`).

## 3. Create the other users (so approval has someone different from the agent)
```bash
TOKEN=$(curl -s -X POST localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@example.com","password":"YOUR_BOOTSTRAP_PASSWORD"}' | sed 's/.*"accessToken":"\([^"]*\)".*/\1/')
curl -s -X POST localhost:8080/api/admin/users -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"email":"approver@example.com","password":"CHOOSE-A-STRONG-PASSWORD","roles":["APPROVER","ENGINEER"]}'
```

## 4. End-to-end demo (real CPU spike, real investigation, approved recovery)
1. Dashboard shows resource `local-host` and a CPU chart updating every 10 s.
2. In another terminal: `./scripts/spike.sh 600`
3. After about 30 s (3 samples above 80%) an incident appears. CloudPilot samples top processes, stores
   evidence, builds hypotheses that cite evidence ids, and asks Ollama for a narrative (labelled unverified; falls back to a template if Ollama is off).
4. A recovery plan `STOP_PROCESS <pid>` appears in "Recovery approval center" with status AWAITING_APPROVAL.
5. Sign in as `approver@example.com` and click "Approve & run". CloudPilot validates (allow-list: stress-ng, stress, yes),
   stops the process, waits up to 60 s for CPU to drop below 80%, then marks the incident RESOLVED.
6. Click "Verify audit chain": expect "Chain valid".

## 5. MCP client and server
The backend exposes MCP at `POST /mcp` (stateless Streamable HTTP, bearer token required). The Java client logs in,
discovers the tools and runs a read-only demo:

```bash
./scripts/mcp-demo.sh
# or target one call:
./scripts/mcp-demo.sh call list_incidents '{"limit":3}'
./scripts/mcp-demo.sh resource cloudpilot://runbooks/incident-response
```

Set `CLOUDPILOT_EMAIL`/`CLOUDPILOT_PASSWORD` to use a non-admin account. Roles are enforced by the server; an
`ENGINEER` token gets a tool error for audit verification, and only `APPROVER`/`ADMIN` can approve a plan, always with
`confirmed=true`. See `docs/PHASE5.md`.

## 6. AI agents (Phase 6)
The runbooks are embedded into pgvector on startup and the four documents are searchable with keyword fallback. The
triage agent returns a structured report; it never approves or executes anything.

```bash
# sign in, pick an incident id, and run triage
TOKEN=$(curl -s -X POST localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@example.com","password":"YOUR_BOOTSTRAP_PASSWORD"}' | sed 's/.*"accessToken":"\([^"]*\)".*/\1/')
curl -s -X POST localhost:8080/api/agents/incidents/1/triage -H "Authorization: Bearer $TOKEN"
curl -s "localhost:8080/api/agents/knowledge/search?q=separation%20of%20duties" -H "Authorization: Bearer $TOKEN"
```

In the dashboard, the **AI agents** panel runs triage, shows the evidence-gated hypotheses and action proposal, and
offers **Request human approval**. That creates a plan requested by the signed-in user; sign in as a different
APPROVER to approve or reject it. `Ctrl+Enter` sends a chat question.

The local model is best-effort. On a slow CPU, a triage call can take a minute; if it exceeds
`cloudpilot.agents.timeout-seconds`, the deterministic report is used. Set `OLLAMA_AGENT_MODEL=llama3.2:1b` for
interactive demos and restart the backend; the default is `llama3.2:3b`. See `docs/PHASE6.md`.

## 7. Tests
```bash
cd backend && mvn -B verify          # Docker must be running (Testcontainers)
```

## 8. Optional: AWS mode (still free if you stay inside your plan)
1. Create a t3.micro in your sandbox account, tag it `cloudpilot:managed=true` and `env=dev`. Terminate it after testing.
2. Create two local AWS CLI profiles: a read-only one (default) with CloudWatch GetMetricStatistics and EC2 Describe*,
   and `cloudpilot-operator` allowed only `ec2:RebootInstances` (condition on tag `cloudpilot:managed=true`) plus `ec2:DescribeInstances`.
3. Run with `CLOUDPILOT_PROVIDER=aws AWS_REGION=ap-south-1` and set `poll-interval-ms` to 60000 or more.
   CloudWatch basic metrics are delayed by about 5 minutes, so detection and verification are slower than in local mode.
4. Keep the $1 AWS Budget alarm from `terraform/main.tf` active.

## 9. Troubleshooting
- App exits at start with a validation error: `JWT_SECRET` missing or shorter than 32 characters.
- `connection refused` to Postgres: run `docker compose ps`; check `.env` password matches.
- No incident appears: CPU must exceed 80% for 3 samples; run the spike with all cores (default).
- Narrative says `template`: Ollama is not running or the model is not pulled (this is a safe fallback).
- Agent triage falls back to `rules-v1`: the local model timed out or produced an uncitable hypothesis. Check
  `ollama ps`, preload the model, or use `OLLAMA_AGENT_MODEL=llama3.2:1b`.
- Chat answers "The local model did not provide a usable answer": the small model leaked a tool call as text or ran
  out of tokens; the deterministic summary is shown instead.
- Recovery plan not created, timeline says "blocked by policy": the top process is not on the allow-list.
- `CREATE EXTENSION vector` fails: the Postgres image must be `pgvector/pgvector:pg16`, not plain `postgres`.
