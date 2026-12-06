CREATE TABLE cloud_resources (
    id           BIGSERIAL PRIMARY KEY,
    provider     VARCHAR(20)  NOT NULL,
    external_id  VARCHAR(200) NOT NULL,
    name         VARCHAR(200),
    type         VARCHAR(50)  NOT NULL,
    state        VARCHAR(50),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (provider, external_id)
);

-- Plain table for MVP. Retention: rows older than 30 days are purged daily.
CREATE TABLE infrastructure_metrics (
    resource_id  BIGINT           NOT NULL REFERENCES cloud_resources(id) ON DELETE CASCADE,
    metric       VARCHAR(50)      NOT NULL,
    ts           TIMESTAMPTZ      NOT NULL,
    value        DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (resource_id, metric, ts)
);
CREATE INDEX idx_metrics_ts ON infrastructure_metrics (ts);

CREATE TABLE incidents (
    id               BIGSERIAL PRIMARY KEY,
    resource_id      BIGINT       NOT NULL REFERENCES cloud_resources(id),
    type             VARCHAR(50)  NOT NULL,
    severity         VARCHAR(20)  NOT NULL,
    status           VARCHAR(20)  NOT NULL,
    title            VARCHAR(255) NOT NULL,
    detected_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    investigated_at  TIMESTAMPTZ,
    resolved_at      TIMESTAMPTZ
);
-- At most one unresolved incident per resource and type (deduplication).
CREATE UNIQUE INDEX uq_open_incident ON incidents (resource_id, type) WHERE status <> 'RESOLVED';

CREATE TABLE incident_events (
    id           BIGSERIAL PRIMARY KEY,
    incident_id  BIGINT      NOT NULL REFERENCES incidents(id),
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    kind         VARCHAR(50) NOT NULL,
    message      TEXT        NOT NULL
);
CREATE INDEX idx_incident_events ON incident_events (incident_id, occurred_at);

CREATE TABLE evidence (
    id            BIGSERIAL PRIMARY KEY,
    incident_id   BIGINT       NOT NULL REFERENCES incidents(id),
    source        VARCHAR(100) NOT NULL,
    description   VARCHAR(255) NOT NULL,
    payload       TEXT         NOT NULL,
    sha256        CHAR(64)     NOT NULL,
    collected_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_evidence_incident ON evidence (incident_id);

CREATE FUNCTION forbid_evidence_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'evidence is immutable';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER evidence_immutable BEFORE UPDATE OR DELETE ON evidence
    FOR EACH ROW EXECUTE FUNCTION forbid_evidence_mutation();

CREATE TABLE investigation_reports (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT      NOT NULL REFERENCES incidents(id),
    revision         INT         NOT NULL,
    hypotheses       TEXT        NOT NULL,  -- JSON, every hypothesis cites evidence ids
    narrative        TEXT        NOT NULL,
    narrative_source VARCHAR(100) NOT NULL, -- 'template' or 'ollama:<model> (unverified AI text)'
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (incident_id, revision)
);

CREATE TABLE recovery_plans (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT       NOT NULL REFERENCES incidents(id),
    action_type      VARCHAR(50)  NOT NULL,
    target_id        VARCHAR(200) NOT NULL,
    risk             VARCHAR(20)  NOT NULL,
    status           VARCHAR(30)  NOT NULL,
    plan_hash        CHAR(64)     NOT NULL,
    requested_by     VARCHAR(255) NOT NULL,
    rationale        TEXT,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at       TIMESTAMPTZ  NOT NULL,
    idempotency_key  VARCHAR(255) NOT NULL UNIQUE
);
CREATE INDEX idx_plans_status ON recovery_plans (status);

CREATE TABLE recovery_approvals (
    id          BIGSERIAL PRIMARY KEY,
    plan_id     BIGINT       NOT NULL REFERENCES recovery_plans(id),
    approver    VARCHAR(255) NOT NULL,
    decision    VARCHAR(20)  NOT NULL,
    decided_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE recovery_executions (
    id                   BIGSERIAL PRIMARY KEY,
    plan_id              BIGINT      NOT NULL UNIQUE REFERENCES recovery_plans(id), -- one execution per plan
    status               VARCHAR(30) NOT NULL,
    detail               TEXT,
    started_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at          TIMESTAMPTZ,
    verified             BOOLEAN,
    verification_detail  TEXT
);
