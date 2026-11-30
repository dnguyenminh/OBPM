-- 1. Outbound Webhook Subscriptions
CREATE TABLE IF NOT EXISTS platform.webhook_subscription (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    subscription_key VARCHAR(128) NOT NULL UNIQUE,
    class_name VARCHAR(128) NOT NULL,
    event_name VARCHAR(64) NOT NULL,
    target_url VARCHAR(512) NOT NULL,
    signing_secret_enc VARCHAR(512) NOT NULL,
    timeout_ms INT NOT NULL DEFAULT 5000,
    max_retries INT NOT NULL DEFAULT 5,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_webhook_sub_lookup
    ON platform.webhook_subscription (class_name, event_name)
    WHERE is_active = TRUE;

-- 2. Shared Outbox Queue for Multi-channel Notifications & Outbound Webhooks
CREATE TABLE IF NOT EXISTS platform.outbound_dispatch (
    id BIGSERIAL PRIMARY KEY,
    dispatch_type VARCHAR(32) NOT NULL,          -- NOTIFICATION | WEBHOOK
    channel VARCHAR(32),                         -- EMAIL, IN_APP, TEAMS, SLACK, HTTP_POST
    recipient VARCHAR(255),                      -- userId, email, or webhook subscription_key
    target_url VARCHAR(512),
    object_id UUID,
    event_name VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING', -- PENDING, PROCESSING, SENT, FAILED, DEAD
    retry_count INT NOT NULL DEFAULT 0,
    max_retries INT NOT NULL DEFAULT 5,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error TEXT,
    traceparent VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_outbound_dispatch_due
    ON platform.outbound_dispatch (next_attempt_at ASC, id ASC)
    WHERE status IN ('PENDING', 'FAILED');

-- 3. In-App Notifications Inbox
CREATE TABLE IF NOT EXISTS platform.in_app_notification (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_user_id VARCHAR(128) NOT NULL,
    event_name VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    is_read BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_in_app_notif_recipient
    ON platform.in_app_notification (recipient_user_id, is_read, created_at DESC);

-- 4. Connector Hub Per-Environment Encrypted Configuration
CREATE TABLE IF NOT EXISTS platform.connector_env_config (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    connector_key VARCHAR(128) NOT NULL,
    env_name VARCHAR(32) NOT NULL,
    base_url VARCHAR(512) NOT NULL,
    auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE',
    auth_secret_enc VARCHAR(512),
    timeout_ms INT NOT NULL DEFAULT 5000,
    max_retries INT NOT NULL DEFAULT 3,
    default_headers JSONB,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (connector_key, env_name)
);

-- 5. Connector Hub Durable Deadletter Queue (with idempotency key deduplication)
CREATE TABLE IF NOT EXISTS platform.connector_deadletter (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    connector_key VARCHAR(128) NOT NULL,
    env_name VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    object_id UUID,
    http_method VARCHAR(16) NOT NULL,
    path VARCHAR(512),
    request_payload JSONB,
    last_error TEXT,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING_REPLAY',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (connector_key, idempotency_key)
);
