-- Parent-Child Object Relationships & Sub-cases
CREATE TABLE IF NOT EXISTS platform.obj_relation (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    parent_object_id UUID NOT NULL REFERENCES platform.obj_instance(id) ON DELETE CASCADE,
    child_object_id UUID NOT NULL REFERENCES platform.obj_instance(id) ON DELETE CASCADE,
    relation_type VARCHAR(32) NOT NULL,          -- COMPOSITION | AGGREGATION
    lifecycle_mode VARCHAR(32) NOT NULL DEFAULT 'LINKED_CASE', -- LINKED_CASE | EMBEDDED_ONLY
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (parent_object_id, child_object_id, relation_type)
);

CREATE INDEX IF NOT EXISTS idx_obj_rel_parent ON platform.obj_relation (parent_object_id);
CREATE INDEX IF NOT EXISTS idx_obj_rel_child ON platform.obj_relation (child_object_id);

-- Versioned Document / Attachment Metadata attached to Business Objects
CREATE TABLE IF NOT EXISTS platform.obj_document (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    object_id UUID NOT NULL REFERENCES platform.obj_instance(id) ON DELETE CASCADE,
    case_instance_id VARCHAR(64),
    task_id VARCHAR(64),
    doc_type VARCHAR(64) NOT NULL,               -- e.g. ID_CARD, INCOME_PROOF, COLLATERAL_DOC
    file_name VARCHAR(255) NOT NULL,
    content_type VARCHAR(128) NOT NULL,
    file_size BIGINT NOT NULL,
    sha256_hex VARCHAR(64) NOT NULL,
    storage_bucket VARCHAR(128) NOT NULL,
    storage_key VARCHAR(512) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    is_latest BOOLEAN NOT NULL DEFAULT TRUE,
    uploaded_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_obj_doc_object_id ON platform.obj_document (object_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_obj_doc_latest ON platform.obj_document (object_id, doc_type) WHERE is_latest = TRUE;
