-- Advanced Worklist Saved Filters (Personal or Role-shared)
CREATE TABLE IF NOT EXISTS platform.worklist_saved_filter (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id VARCHAR(64) NOT NULL,
    class_name VARCHAR(128) NOT NULL,
    filter_name VARCHAR(128) NOT NULL,
    is_shared_role VARCHAR(64),                  -- NULL = personal; non-null = shared by role
    filter_ast JSONB,                            -- Optional additional ConditionNode AST
    sort_by VARCHAR(64) NOT NULL DEFAULT 'urgency_score',
    sort_dir VARCHAR(4) NOT NULL DEFAULT 'DESC',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (owner_user_id, class_name, filter_name)
);

CREATE INDEX IF NOT EXISTS idx_saved_filter_owner
    ON platform.worklist_saved_filter (owner_user_id, class_name);
