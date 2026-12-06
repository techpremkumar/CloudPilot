-- Phase 6: specialised agents and retrieval-augmented knowledge.
-- The extension is also created by Spring AI's PgVectorStore initialiser; doing it here keeps the
-- database self-describing and makes the dependency explicit in the migration history.
CREATE EXTENSION IF NOT EXISTS vector;

-- Every agent invocation is recorded with its input/output and the model that produced it.
-- The agent never executes an action: proposals are converted into recovery plans by a human call.
CREATE TABLE agent_runs (
    id           BIGSERIAL PRIMARY KEY,
    incident_id  BIGINT       REFERENCES incidents(id),
    agent        VARCHAR(40)  NOT NULL,
    status       VARCHAR(30)  NOT NULL,
    model        VARCHAR(120) NOT NULL,
    source       VARCHAR(60)  NOT NULL,   -- 'deterministic' or 'ollama:<model>'
    input        TEXT         NOT NULL,   -- redacted caller request
    output       TEXT         NOT NULL,   -- structured report/reply JSON
    duration_ms  BIGINT       NOT NULL,
    created_by   VARCHAR(255) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_agent_runs_incident ON agent_runs (incident_id, created_at DESC);
CREATE INDEX idx_agent_runs_created ON agent_runs (created_at DESC);

-- Bookkeeping for the runbook/policy documents indexed into pgvector. The vectors themselves live in
-- cloudpilot_knowledge (created and maintained by Spring AI's PgVectorStore).
CREATE TABLE knowledge_documents (
    id         BIGSERIAL PRIMARY KEY,
    uri        VARCHAR(300) NOT NULL UNIQUE,
    title      VARCHAR(300) NOT NULL,
    sha256     CHAR(64)     NOT NULL,
    chunks     INT          NOT NULL,
    embedded   BOOLEAN      NOT NULL DEFAULT false,
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
