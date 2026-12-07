-- V5__phase8_cost_intelligence_engine.sql
-- Phase 8: Intelligent Cloud Cost Intelligence Engine

-- cloud_cost_records table
CREATE TABLE IF NOT EXISTS cloud_cost_records (
    id BIGSERIAL PRIMARY KEY,
    provider VARCHAR(50) NOT NULL,
    account_id VARCHAR(100),
    service_name VARCHAR(100) NOT NULL,
    region VARCHAR(50),
    usage_type VARCHAR(100),
    resource_id BIGINT,
    amount NUMERIC(15,2) NOT NULL,
    currency VARCHAR(3) DEFAULT 'USD',
    billing_date DATE NOT NULL,
    ingestion_timestamp TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

-- cost_anomalies table
CREATE TABLE IF NOT EXISTS cost_anomalies (
    id BIGSERIAL PRIMARY KEY,
    service_name VARCHAR(100) NOT NULL,
    region VARCHAR(50),
    previous_amount NUMERIC(15,2) NOT NULL,
    current_amount NUMERIC(15,2) NOT NULL,
    percentage_change NUMERIC(10,2) NOT NULL,
    severity VARCHAR(20) NOT NULL DEFAULT 'MEDIUM',
    evidence JSONB,
    detected_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE'
);

-- resource_utilization_snapshots table
CREATE TABLE IF NOT EXISTS resource_utilization_snapshots (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL,
    resource_type VARCHAR(50) NOT NULL,
    metric_name VARCHAR(50) NOT NULL,
    metric_value NUMERIC(10,2) NOT NULL,
    metric_unit VARCHAR(20),
    observation_window VARCHAR(50) NOT NULL,
    collected_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

-- optimization_recommendations table
CREATE TABLE IF NOT EXISTS optimization_recommendations (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL,
    recommendation_type VARCHAR(50) NOT NULL,
    estimated_monthly_cost NUMERIC(15,2) NOT NULL,
    estimated_monthly_savings NUMERIC(15,2),
    currency VARCHAR(3) DEFAULT 'USD',
    risk_level VARCHAR(20) NOT NULL DEFAULT 'MEDIUM',
    confidence NUMERIC(5,2) NOT NULL DEFAULT 0.5,
    evidence JSONB,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

-- cost_forecasts table
CREATE TABLE IF NOT EXISTS cost_forecasts (
    id BIGSERIAL PRIMARY KEY,
    forecast_period VARCHAR(50) NOT NULL,
    estimated_amount NUMERIC(15,2) NOT NULL,
    currency VARCHAR(3) DEFAULT 'USD',
    forecasting_method VARCHAR(100) NOT NULL,
    historical_window INTEGER NOT NULL,
    confidence_information JSONB,
    generated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

-- cost_analysis_runs table
CREATE TABLE IF NOT EXISTS cost_analysis_runs (
    id BIGSERIAL PRIMARY KEY,
    analysis_type VARCHAR(50) NOT NULL,
    execution_status VARCHAR(20) NOT NULL DEFAULT 'RUNNING',
    started_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    completed_at TIMESTAMP WITH TIME ZONE,
    result_summary JSONB
);