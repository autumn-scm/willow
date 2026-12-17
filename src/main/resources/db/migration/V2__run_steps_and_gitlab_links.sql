-- Drill-down support: which GitLab item a run belongs to, where to link to, and what it did.
-- item_type/item_iid are NULL for older rows; readers fall back to target_type/target_iid.
ALTER TABLE kpi_logs ADD COLUMN item_type TEXT;        -- 'ISSUE' | 'MERGE_REQUEST' | 'PIPELINE'
ALTER TABLE kpi_logs ADD COLUMN item_iid TEXT;
ALTER TABLE kpi_logs ADD COLUMN project_path TEXT;     -- e.g. 'group/project'
ALTER TABLE kpi_logs ADD COLUMN project_web_url TEXT;  -- from the GitLab webhook payload

-- One row per outbound model/tool call of a run. Never stores arguments, prompts or responses.
CREATE TABLE kpi_run_steps (
    run_id TEXT NOT NULL REFERENCES kpi_logs (id) ON DELETE CASCADE,
    seq INTEGER NOT NULL,
    call_type TEXT NOT NULL,                     -- 'MODEL' | 'TOOL'
    port TEXT NOT NULL,
    operation TEXT NOT NULL,
    status TEXT NOT NULL,                        -- 'OK' | 'FAILED'
    error_type TEXT,
    model TEXT,
    tokens_input INTEGER NOT NULL DEFAULT 0,
    tokens_output INTEGER NOT NULL DEFAULT 0,
    cost_eur REAL NOT NULL DEFAULT 0.0,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (run_id, seq)
);

CREATE INDEX idx_kpi_logs_item ON kpi_logs (project_id, item_type, item_iid);

-- Fix rate and cost per merged fix need to know which merge requests Willow's fix runs produced.
ALTER TABLE kpi_logs ADD COLUMN proposed_merge_request_iid TEXT;   -- MR the run opened or committed to
ALTER TABLE kpi_logs ADD COLUMN fix_attempt INTEGER NOT NULL DEFAULT 0; -- 1 when the run tried to fix code
