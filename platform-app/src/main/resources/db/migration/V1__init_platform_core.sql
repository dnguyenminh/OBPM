-- Dual-schema OO-BPM Foundation (PostgreSQL 16)
CREATE SCHEMA IF NOT EXISTS platform;
CREATE SCHEMA IF NOT EXISTS flowable;

-- 1. Metadata Class Definition (Inheritance + Immutable Published Versions)
CREATE TABLE IF NOT EXISTS platform.class_def (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    class_name VARCHAR(128) NOT NULL,
    version INT NOT NULL,
    parent_class VARCHAR(128),
    json_schema JSONB NOT NULL,
    expose_mapping JSONB,
    status VARCHAR(24) NOT NULL DEFAULT 'DRAFT',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_class_def_name_ver UNIQUE (class_name, version)
);

-- 2. Authoritative Write Model (Business Object Instance)
CREATE TABLE IF NOT EXISTS platform.obj_instance (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    class_name VARCHAR(128) NOT NULL,
    schema_version INT NOT NULL,
    case_instance_id VARCHAR(64),
    process_instance_id VARCHAR(64),
    case_state VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    payload JSONB NOT NULL,
    opt_lock_version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_obj_instance_class_ver ON platform.obj_instance (class_name, schema_version, case_state);
CREATE INDEX IF NOT EXISTS idx_obj_instance_case_id ON platform.obj_instance (case_instance_id);
CREATE INDEX IF NOT EXISTS idx_obj_instance_proc_id ON platform.obj_instance (process_instance_id);
CREATE INDEX IF NOT EXISTS idx_obj_instance_payload_gin ON platform.obj_instance USING GIN (payload);

-- 3. Immutable Delta Audit Trail
CREATE TABLE IF NOT EXISTS platform.audit_log (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    object_id UUID NOT NULL,
    class_name VARCHAR(128) NOT NULL,
    schema_version INT NOT NULL,
    action_type VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    actor_role VARCHAR(128),
    task_id VARCHAR(64),
    reason TEXT,
    correlation_id VARCHAR(128),
    delta_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_audit_log_object ON platform.audit_log (object_id, created_at DESC);

-- 4. Transactional Outbox for CQRS Read Model Synchronization
CREATE TABLE IF NOT EXISTS platform.outbox_event (
    id BIGSERIAL PRIMARY KEY,
    object_id UUID NOT NULL,
    class_name VARCHAR(128) NOT NULL,
    case_instance_id VARCHAR(64),
    event_type VARCHAR(64) NOT NULL DEFAULT 'OBJECT_CHANGED',
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    retry_count INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error TEXT,
    traceparent VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_outbox_event_due
    ON platform.outbox_event (next_attempt_at ASC, id ASC)
    WHERE status IN ('PENDING', 'FAILED');
CREATE INDEX IF NOT EXISTS idx_outbox_event_object ON platform.outbox_event (object_id, status);

-- 5. RBAC/ABAC Policy AST Definitions
CREATE TABLE IF NOT EXISTS platform.access_policy (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    class_name VARCHAR(128) NOT NULL,
    action VARCHAR(32) NOT NULL,
    required_role VARCHAR(64) NOT NULL,
    condition_ast JSONB NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_access_policy_lookup
    ON platform.access_policy (class_name, action)
    WHERE is_active = TRUE;

-- 6. SLA Timer Instances
CREATE TABLE IF NOT EXISTS platform.sla_instance (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    object_id UUID NOT NULL REFERENCES platform.obj_instance(id) ON DELETE CASCADE,
    class_name VARCHAR(128) NOT NULL,
    sla_name VARCHAR(128) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    base_urgency INT NOT NULL DEFAULT 20,
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    paused_at TIMESTAMPTZ,
    deadline_at TIMESTAMPTZ NOT NULL,
    remaining_seconds BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_sla_instance_object ON platform.sla_instance (object_id, status, deadline_at ASC);
CREATE INDEX IF NOT EXISTS idx_sla_instance_due ON platform.sla_instance (deadline_at ASC) WHERE status = 'ACTIVE';

-- 7. Flat CQRS Read Model Table for LoanOrder
CREATE TABLE IF NOT EXISTS platform.idx_loanorder (
    object_id UUID PRIMARY KEY REFERENCES platform.obj_instance(id) ON DELETE CASCADE,
    class_name VARCHAR(128) NOT NULL DEFAULT 'LoanOrder',
    schema_version INT NOT NULL DEFAULT 1,
    case_instance_id VARCHAR(64),
    case_state VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    active_assignees TEXT[] NOT NULL DEFAULT '{}',
    active_candidate_groups TEXT[] NOT NULL DEFAULT '{}',
    urgency_score INT NOT NULL DEFAULT 10,
    next_sla_deadline TIMESTAMPTZ,
    customer_name VARCHAR(255),
    loan_amount NUMERIC(18, 2),
    loan_status VARCHAR(64),
    branch_code VARCHAR(64),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_loanorder_worklist
    ON platform.idx_loanorder (case_state, urgency_score DESC, next_sla_deadline ASC NULLS LAST, updated_at ASC);
CREATE INDEX IF NOT EXISTS idx_loanorder_assignees_gin ON platform.idx_loanorder USING GIN (active_assignees);
CREATE INDEX IF NOT EXISTS idx_loanorder_groups_gin ON platform.idx_loanorder USING GIN (active_candidate_groups);
CREATE INDEX IF NOT EXISTS idx_loanorder_branch ON platform.idx_loanorder (branch_code, loan_status);

-- 8. Seed Base Class Definitions (WorkObject -> LoanOrder)
INSERT INTO platform.class_def (class_name, version, parent_class, json_schema, expose_mapping, status)
VALUES (
    'WorkObject',
    1,
    NULL,
    '{
      "type": "object",
      "properties": {
        "customer": {
          "type": "object",
          "properties": {
            "name": { "type": "string", "minLength": 1 },
            "nationalId": { "type": "string", "minLength": 6 }
          },
          "required": ["name"]
        }
      },
      "required": ["customer"]
    }'::jsonb,
    '{
      "customer_name": "/customer/name"
    }'::jsonb,
    'PUBLISHED'
)
ON CONFLICT (class_name, version) DO NOTHING;

INSERT INTO platform.class_def (class_name, version, parent_class, json_schema, expose_mapping, status)
VALUES (
    'LoanOrder',
    1,
    'WorkObject',
    '{
      "type": "object",
      "properties": {
        "loan": {
          "type": "object",
          "properties": {
            "amount": { "type": "number", "minimum": 1 },
            "status": { "type": "string", "enum": ["DRAFT", "SUBMITTED", "UNDER_REVIEW", "APPROVED", "REJECTED", "DISBURSED"] },
            "branchCode": { "type": "string", "minLength": 1 },
            "approvalNote": { "type": "string" }
          },
          "required": ["amount", "status", "branchCode"]
        },
        "collaterals": {
          "type": "array",
          "items": {
            "type": "object",
            "properties": {
              "type": { "type": "string" },
              "value": { "type": "number", "minimum": 0 }
            }
          }
        }
      },
      "required": ["loan"]
    }'::jsonb,
    '{
      "loan_amount": "/loan/amount",
      "loan_status": "/loan/status",
      "branch_code": "/loan/branchCode"
    }'::jsonb,
    'PUBLISHED'
)
ON CONFLICT (class_name, version) DO NOTHING;

-- 9. Seed Default ABAC Policies for LoanOrder
INSERT INTO platform.access_policy (class_name, action, required_role, condition_ast, is_active)
SELECT 'LoanOrder', 'READ', 'CREDIT_OFFICER',
       '{"type":"COMPARE","field":"branch_code","op":"EQ","userAttr":"branchCode"}'::jsonb,
       TRUE
WHERE NOT EXISTS (
    SELECT 1 FROM platform.access_policy
    WHERE class_name = 'LoanOrder' AND action = 'READ' AND required_role = 'CREDIT_OFFICER'
);

INSERT INTO platform.access_policy (class_name, action, required_role, condition_ast, is_active)
SELECT 'LoanOrder', 'UPDATE', 'CREDIT_OFFICER',
       '{"type":"COMPARE","field":"branch_code","op":"EQ","userAttr":"branchCode"}'::jsonb,
       TRUE
WHERE NOT EXISTS (
    SELECT 1 FROM platform.access_policy
    WHERE class_name = 'LoanOrder' AND action = 'UPDATE' AND required_role = 'CREDIT_OFFICER'
);

INSERT INTO platform.access_policy (class_name, action, required_role, condition_ast, is_active)
SELECT 'LoanOrder', 'READ', 'SENIOR_APPROVER',
       '{"type":"COMPARE","field":"loan_amount","op":"LTE","userAttr":"approvalLimit"}'::jsonb,
       TRUE
WHERE NOT EXISTS (
    SELECT 1 FROM platform.access_policy
    WHERE class_name = 'LoanOrder' AND action = 'READ' AND required_role = 'SENIOR_APPROVER'
);
