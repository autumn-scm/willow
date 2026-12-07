-- V1__init_willow_sqlite.sql

-- 1. Idempotency guard: blocks duplicate GitLab webhooks and duplicate runs on the same commit/event
CREATE TABLE processed_events (
    event_key TEXT PRIMARY KEY,                  -- e.g. 'GITLAB:<event-uuid>' or 'MR_COMMIT:<projectId>:<mrIid>:<headSha>'
    source TEXT NOT NULL,                        -- 'GITLAB' | 'JIRA'
    use_case TEXT NOT NULL,                      -- 'TRIAGE' | 'ISSUE_FIX' | 'MR_REVIEW' | 'COMMENT_FIX' | 'PIPELINE_FIX' | 'SECURITY_CHECK'
    project_id TEXT NOT NULL,
    processed_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_processed_events_time ON processed_events (processed_at);

-- 2. KPI & Cost Ledger: powers the Colruyt evaluation dashboard & weekly cost reports
CREATE TABLE kpi_logs (
    id TEXT PRIMARY KEY,                         -- Application-generated UUIDv7 string
    project_id TEXT NOT NULL,
    use_case TEXT NOT NULL,                      -- 'TRIAGE' | 'ISSUE_FIX' | 'MR_REVIEW' | 'COMMENT_FIX' | 'PIPELINE_FIX' | 'SECURITY_CHECK'
    target_type TEXT NOT NULL,                   -- 'ISSUE' | 'MERGE_REQUEST' | 'PIPELINE'
    target_iid TEXT NOT NULL,                    -- GitLab IID or Jira Key
    status TEXT NOT NULL,                        -- 'COMPLETED' | 'SKIPPED' | 'FAILED' | 'BUDGET_EXCEEDED'
    model_used TEXT,                             -- Comma-separated models or 'NONE (deterministic)'
    tokens_input INTEGER NOT NULL DEFAULT 0,
    tokens_output INTEGER NOT NULL DEFAULT 0,
    cost_eur REAL NOT NULL DEFAULT 0.0,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    decision_summary TEXT,                       -- Concise 1-line summary (e.g. "risk::high (db/migration); 2 inline comments")
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_kpi_logs_project_created ON kpi_logs (project_id, created_at DESC);
CREATE INDEX idx_kpi_logs_use_case ON kpi_logs (use_case, created_at DESC);

-- 3. Quality & Guardrail Feedback Events (overrides, resolved comments, merged MRs, secret redactions)
CREATE TABLE kpi_feedback_events (
    id TEXT PRIMARY KEY,                         -- Application-generated UUIDv7 string
    project_id TEXT NOT NULL,
    target_iid TEXT,
    metric_type TEXT NOT NULL,                   -- 'TRIAGE_OVERRIDDEN' | 'COMMENT_RESOLVED' | 'COMMENT_DISMISSED' | 'MR_MERGED' | 'GUARDRAIL_REDACTION'
    metric_value REAL NOT NULL DEFAULT 1.0,
    detail_tag TEXT,                             -- e.g. 'GITLAB_TOKEN', 'team::payments' (never stores secrets)
    recorded_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_kpi_feedback_project_time ON kpi_feedback_events (project_id, recorded_at DESC);

-- 4. Durable, bounded count of automatic pipeline-fix attempts per merge request
CREATE TABLE pipeline_fix_attempts (
    project_id TEXT NOT NULL,
    merge_request_iid TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    PRIMARY KEY (project_id, merge_request_iid)
);
