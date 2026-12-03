-- V1__init_willow_schema.sql

CREATE TABLE webhook_events (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    source VARCHAR(32) NOT NULL,                 -- 'GITLAB' | 'JIRA'
    external_event_id VARCHAR(255) NOT NULL,     -- X-Gitlab-Event-UUID or hash of payload+timestamp
    event_type VARCHAR(100) NOT NULL,            -- e.g., 'Issue Hook', 'Merge Request Hook', 'Note Hook', 'Pipeline Hook'
    project_id VARCHAR(128) NOT NULL,
    payload JSONB NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_webhook_source_event UNIQUE (source, external_event_id)
);

CREATE TABLE jobs (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    webhook_event_id UUID REFERENCES webhook_events(id),
    use_case VARCHAR(32) NOT NULL,               -- 'TRIAGE' | 'ISSUE_FIX' | 'MR_REVIEW' | 'COMMENT_FIX' | 'PIPELINE_FIX' | 'SECURITY_CHECK'
    status VARCHAR(32) NOT NULL,                 -- 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'SKIPPED' | 'BUDGET_EXCEEDED'
    project_id VARCHAR(128) NOT NULL,
    target_type VARCHAR(32) NOT NULL,            -- 'ISSUE' | 'MERGE_REQUEST' | 'PIPELINE'
    target_iid VARCHAR(64) NOT NULL,             -- GitLab IID or Jira Key
    lock_key VARCHAR(255) NOT NULL,              -- e.g., 'gitlab:123:mr:45' to serialize concurrent jobs on same target
    current_step VARCHAR(64),
    context_state JSONB NOT NULL DEFAULT '{}'::jsonb, -- Checkpoint state surviving crashes
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 3,
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    tokens_input INT NOT NULL DEFAULT 0,
    tokens_output INT NOT NULL DEFAULT 0,
    estimated_cost_eur NUMERIC(10, 6) NOT NULL DEFAULT 0,
    budget_cost_eur NUMERIC(10, 6) NOT NULL DEFAULT 0.25,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_jobs_poll ON jobs (status, next_run_at) WHERE status IN ('PENDING', 'RUNNING');
CREATE INDEX idx_jobs_project_created ON jobs (project_id, created_at DESC);
CREATE INDEX idx_jobs_target ON jobs (project_id, target_type, target_iid);

CREATE TABLE job_steps (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    job_id UUID NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    step_index INT NOT NULL,
    step_name VARCHAR(64) NOT NULL,              -- e.g., 'LOAD_RULES', 'DETERMINISTIC_TRIAGE', 'REDACT_PROMPT', 'LLM_CALL', 'POST_COMMENT'
    status VARCHAR(32) NOT NULL,                 -- 'STARTED' | 'COMPLETED' | 'FAILED' | 'SKIPPED'
    model_used VARCHAR(128),
    tokens_input INT NOT NULL DEFAULT 0,
    tokens_output INT NOT NULL DEFAULT 0,
    cost_eur NUMERIC(10, 6) NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    decision_reason TEXT,                        -- Human-readable audit trail ("why this label", "risk=HIGH due to db/migration")
    redacted_prompt TEXT,                        -- Stored ONLY after Guardrails redaction
    raw_response TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_job_steps_job_id ON job_steps (job_id, step_index);

CREATE TABLE rules_cache (
    project_id VARCHAR(128) PRIMARY KEY,
    ref_sha VARCHAR(64) NOT NULL,
    rules_yaml TEXT,
    agents_md TEXT,
    parsed_rules JSONB NOT NULL,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE kpi_feedback_events (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    project_id VARCHAR(128) NOT NULL,
    job_id UUID REFERENCES jobs(id),
    metric_type VARCHAR(64) NOT NULL,            -- 'TRIAGE_OVERRIDDEN' | 'COMMENT_RESOLVED' | 'COMMENT_DISMISSED' | 'MR_MERGED' | 'GUARDRAIL_REDACTION'
    metric_value NUMERIC(10, 2) NOT NULL DEFAULT 1,
    details JSONB NOT NULL DEFAULT '{}'::jsonb,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_kpi_project_time ON kpi_feedback_events (project_id, recorded_at DESC);
