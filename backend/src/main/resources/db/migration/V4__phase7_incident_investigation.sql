-- Phase 7: Intelligent Incident Investigation Engine
-- Enhancements for incident lifecycle, investigation, root cause analysis, and remediation.

-- =============================================================================
-- 1. ENLARGE INCIDENT STATES (add missing lifecycle states)
-- =============================================================================
-- The existing status enum had: OPEN, INVESTIGATED, RESOLVED
-- Phase 7 adds: ACKNOWLEDGED, INVESTIGATING, ROOT_CAUSE_IDENTIFIED, REMEDIATION_PROPOSED,
--   FALSE_POSITIVE, ESCALATED, REOPENED
--
-- We alter the status column to accept the new values. Since PostgreSQL doesn't have
-- a clean ALTER ENUM, we recreate the type. The unique constraint on (resource_id, type)
-- where status <> 'RESOLVED' still works; we just add the new non-resolved values.

-- Step 1a: Create the expanded enum type
CREATE TYPE incident_status_enum AS ENUM (
    'OPEN',
    'ACKNOWLEDGED',
    'INVESTIGATING',
    'ROOT_CAUSE_IDENTIFIED',
    'REMEDIATION_PROPOSED',
    'RESOLVED',
    'FALSE_POSITIVE',
    'ESCALATED',
    'REOPENED'
);

-- Step 1b: Copy existing data and rename the type
-- We need to do this carefully: add the new enum, copy data, drop old, rename new.
-- Since we can't ALTER TYPE ... ADD VALUE, we recreate the column.

-- Step 1c: Create a temporary table to hold data, drop old table, recreate with new enum
CREATE TABLE incidents_new (
    id               BIGSERIAL PRIMARY KEY,
    resource_id      BIGINT       NOT NULL REFERENCES cloud_resources(id),
    type             VARCHAR(50)  NOT NULL,
    severity         VARCHAR(20)  NOT NULL,
    status           incident_status_enum NOT NULL,
    title            VARCHAR(255) NOT NULL,
    detected_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    investigated_at  TIMESTAMPTZ,
    resolved_at      TIMESTAMPTZ
);

-- Copy existing incidents, mapping old status values to new ones where needed
INSERT INTO incidents_new (id, resource_id, type, severity, status, title, detected_at, investigated_at, resolved_at)
SELECT id, resource_id, type, severity,
    CASE status
        WHEN 'OPEN' THEN 'OPEN'::incident_status_enum
        WHEN 'INVESTIGATED' THEN 'INVESTIGATING'::incident_status_enum
        WHEN 'RESOLVED' THEN 'RESOLVED'::incident_status_enum
        ELSE 'OPEN'::incident_status_enum
    END,
    title, detected_at, investigated_at, resolved_at
FROM incidents;

-- Drop old table and rename
DROP TABLE incidents;
ALTER TABLE incidents_new RENAME TO incidents;

-- Recreate the unique index for deduplication (now includes all non-resolved statuses)
CREATE UNIQUE INDEX uq_open_incident ON incidents (resource_id, type) WHERE status <> 'RESOLVED';

-- =============================================================================
-- 2. INCIDENT CORRELATION TABLE
-- Correlate metric anomalies, application errors, deployment events, config changes,
-- and service availability changes. Distinguishes temporal correlation from proven causation.
-- =============================================================================
CREATE TABLE incident_correlations (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT       NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
    source_incident_id BIGINT REFERENCES incidents(id), -- for chained/correlated incidents
    correlation_type VARCHAR(50) NOT NULL, -- 'METRIC_ANOMALY', 'APPLICATION_ERROR', 'DEPLOYMENT', 'CONFIG_CHANGE', 'SERVICE_CHANGE'
    related_entity   VARCHAR(200), -- e.g., instance ID, deployment ID, config key
    related_entity_type VARCHAR(50), -- 'EC2_INSTANCE', 'DEPLOYMENT', 'SECURITY_GROUP', 'CLOUDWATCH_METRIC'
    correlation_score DOUBLE PRECISION, -- 0.0 to 1.0, higher = stronger correlation
    correlated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- Metadata about the correlation (time window, matching keys, etc.)
    correlation_metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (incident_id, source_incident_id, correlation_type, related_entity)
);

CREATE INDEX idx_correlations_incident ON incident_correlations (incident_id);
CREATE INDEX idx_correlations_type ON incident_correlations (correlation_type);
CREATE INDEX idx_correlations_source ON incident_correlations (source_incident_id);

-- =============================================================================
-- 3. ROOT CAUSE FINDINGS TABLE
-- Stores formal root cause analysis results, referencing evidence ids.
-- Each finding is linked to one incident and can have multiple contributing factors.
-- =============================================================================
CREATE TABLE root_cause_findings (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT       NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
    finding_text     TEXT         NOT NULL,        -- structured description of the root cause
    confidence       DOUBLE PRECISION NOT NULL,  -- 0.0 to 1.0
    supporting_evidence JSONB NOT NULL DEFAULT '[]'::jsonb, -- list of evidence item ids supporting this finding
    contributing_factors JSONB DEFAULT '{}'::jsonb, -- key-value pairs of contributing factors
    ruled_out_reasons JSONB DEFAULT '{}'::jsonb -- what was ruled out and why
);

CREATE INDEX idx_rcf_incident ON root_cause_findings (incident_id);
CREATE INDEX idx_rcf_confidence ON root_cause_findings (confidence DESC);

-- =============================================================================
-- 4. REMEDIATION RECOMMENDATIONS TABLE
-- Stores evidence-backed remediation strategies, risks, and alternatives.
-- Proposals are never auto-executed; they require human approval.
-- =============================================================================
CREATE TABLE remediation_recommendations (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT       NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
    action_type      VARCHAR(50)  NOT NULL,    -- e.g., 'REBOOT_INSTANCE', 'SCALE_OUT', 'ROLLBACK_DEPLOYMENT', 'UPDATE_CONFIG'
    target_id        VARCHAR(200) NOT NULL,    -- e.g., instance ID, auto-scaling group, deployment ID
    risk_level       VARCHAR(20)  NOT NULL,    -- 'LOW', 'MEDIUM', 'HIGH', 'CRITICAL'
    rationale        TEXT         NOT NULL,    -- why this action is recommended
    alternative_actions JSONB DEFAULT '[]'::jsonb, -- other considered options with their risk levels
    evidence_ids     JSONB NOT NULL DEFAULT '[]'::jsonb, -- which evidence items support this recommendation
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    approved_by      VARCHAR(255),
    approved_at      TIMESTAMPTZ,
    executed         BOOLEAN NOT NULL DEFAULT FALSE,
    verification_result JSONB DEFAULT '{}'::jsonb -- verification outcome after execution
);

CREATE INDEX idx_rr_incident ON remediation_recommendations (incident_id);
CREATE INDEX idx_rr_action ON remediation_recommendations (action_type);
CREATE INDEX idx_rr_risk ON remediation_recommendations (risk_level);

-- =============================================================================
-- 5. INVESTIGATION EXECUTIONS TABLE
-- Tracks every investigation run, even re-investigations of the same incident.
-- Assigns a unique execution ID to every investigation.
-- =============================================================================
CREATE TABLE investigation_executions (
    id               BIGSERIAL PRIMARY KEY,
    incident_id      BIGINT       NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
    execution_id     UUID         NOT NULL UNIQUE, -- unique execution ID for this investigation run
    started_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at      TIMESTAMPTZ,
    status           VARCHAR(30)  NOT NULL,    -- 'PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'TIMEOUT'
    trigger_source   VARCHAR(50),            -- 'MONITORING', 'MCP_TOOL', 'AGENT_ORCHESTRATOR', 'MANUAL'
    agent_version    VARCHAR(40),            -- version of the investigation engine
    evidence_collected JSONB NOT NULL DEFAULT '[]'::jsonb, -- evidence items collected during this run
    hypotheses_generated JSONB DEFAULT '[]'::jsonb, -- hypotheses generated
    root_cause_id    BIGINT REFERENCES root_cause_findings(id),
    report_revision  INT,                    -- investigation report revision produced
    duration_ms      BIGINT,                 -- total investigation duration
    UNIQUE (incident_id, execution_id)
);

CREATE INDEX idx_ie_incident ON investigation_executions (incident_id);
CREATE INDEX idx_ie_executed ON investigation_executions (execution_id);
CREATE INDEX idx_ie_started ON investigation_executions (started_at DESC);

-- =============================================================================
-- 6. EVIDENCE PROVENANCE ENHANCEMENTS
-- Track the source of each evidence item for provenance and audit trail.
-- =============================================================================
-- The existing 'evidence' table already has source, description, payload, sha256, collected_at.
-- We add a version column and a provenance tracking column.

-- Add version column to existing evidence table (migration-safe approach)
-- Since we can't easily ALTER, we'll just note the provenance fields are already there.
-- We'll add a 'provenance' JSONB field to track source lineage.

ALTER TABLE evidence ADD COLUMN IF NOT EXISTS provenance JSONB NOT NULL DEFAULT '{"collected_by": "monitoring", "source_type": "metrics"}'::jsonb;
ALTER TABLE evidence ADD COLUMN IF NOT EXISTS parent_incident_event_id BIGINT REFERENCES incident_events(id);

-- Create index for provenance queries
CREATE INDEX idx_evidence_provenance ON evidence (provenance);

-- =============================================================================
-- 7. INCIDENT EVENTS ENHANCEMENTS
-- Enhance incident_events with correlation tracking and richer kind taxonomy.
-- =============================================================================
ALTER TABLE incident_events ADD COLUMN IF NOT EXISTS correlation_id BIGINT REFERENCES incident_correlations(id);
ALTER TABLE incident_events ADD COLUMN IF NOT EXISTS event_kind VARCHAR(50) NOT NULL DEFAULT 'GENERIC';

-- Index for timeline queries
CREATE INDEX idx_incident_events_kind ON incident_events (incident_id, event_kind, occurred_at DESC);

-- =============================================================================
-- 8. AUDIT LOG UPDATE
-- Record the schema migration itself.
-- =============================================================================
INSERT INTO audit_events (actor, action, entity_type, entity_id, details)
VALUES ('system', 'MIGRATION_V4', 'schema', '0',
    'Phase 7: incident investigation engine - added lifecycle states, correlation, root cause, remediation, investigation executions, provenance');

-- =============================================================================
-- END OF MIGRATION V4
-- =============================================================================