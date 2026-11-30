package com.platform.bpm.core.dispatch;

import com.platform.bpm.core.dispatch.OutboundDispatchModels.DispatchType;
import com.platform.bpm.core.dispatch.OutboundDispatchModels.EnqueueNotificationCommand;
import com.platform.bpm.core.dispatch.OutboundDispatchModels.RegisterWebhookRequest;
import com.platform.bpm.core.dispatch.OutboundDispatchModels.WebhookTarget;
import com.platform.bpm.core.tracing.TraceContextHelper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Atomically enqueues multi-channel notifications and outbound webhooks into
 * {@code platform.outbound_dispatch} within the caller's business transaction.
 */
@Service
public class OutboundDispatchService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final TraceContextHelper traceHelper;

    public OutboundDispatchService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            TraceContextHelper traceHelper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.traceHelper = traceHelper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueNotification(EnqueueNotificationCommand cmd) {
        String traceparent = traceHelper.currentTraceparent();
        Instant attemptAt = cmd.nextAttemptAt() != null ? cmd.nextAttemptAt() : Instant.now();

        jdbcTemplate.update("""
                INSERT INTO platform.outbound_dispatch (
                    dispatch_type, channel, recipient, target_url, object_id,
                    event_name, payload, status, retry_count, max_retries,
                    next_attempt_at, traceparent
                ) VALUES (?, ?, ?, NULL, ?, ?, ?::jsonb, 'PENDING', 0, 5, ?, ?)
                """,
                DispatchType.NOTIFICATION.name(),
                cmd.channel(),
                cmd.recipient(),
                cmd.objectId(),
                cmd.eventName(),
                objectMapper.writeValueAsString(cmd.payload()),
                Timestamp.from(attemptAt),
                traceparent
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueWebhooksForEvent(String className, String eventName, UUID objectId, JsonNode eventPayload) {
        List<WebhookTarget> targets = jdbcTemplate.query("""
                SELECT subscription_key, target_url, signing_secret_enc, timeout_ms, max_retries
                FROM platform.webhook_subscription
                WHERE class_name = ? AND event_name = ? AND is_active = TRUE
                """,
                (rs, rowNum) -> new WebhookTarget(
                        rs.getString("subscription_key"),
                        rs.getString("target_url"),
                        rs.getString("signing_secret_enc"),
                        rs.getInt("timeout_ms"),
                        rs.getInt("max_retries")
                ),
                className,
                eventName
        );

        if (targets.isEmpty()) {
            return;
        }

        String traceparent = traceHelper.currentTraceparent();
        String jsonBody = objectMapper.writeValueAsString(eventPayload);
        Timestamp now = Timestamp.from(Instant.now());

        for (WebhookTarget target : targets) {
            jdbcTemplate.update("""
                    INSERT INTO platform.outbound_dispatch (
                        dispatch_type, channel, recipient, target_url, object_id,
                        event_name, payload, status, retry_count, max_retries,
                        next_attempt_at, traceparent
                    ) VALUES (?, 'HTTP_POST', ?, ?, ?, ?, ?::jsonb, 'PENDING', 0, ?, ?, ?)
                    """,
                    DispatchType.WEBHOOK.name(),
                    target.subscriptionKey(),
                    target.targetUrl(),
                    objectId,
                    eventName,
                    jsonBody,
                    target.maxRetries(),
                    now,
                    traceparent
            );
        }
    }

    @Transactional
    public UUID registerWebhookSubscription(RegisterWebhookRequest req) {
        UUID id = UUID.randomUUID();
        int timeoutMs = req.timeoutMs() > 0 ? req.timeoutMs() : 5000;
        int maxRetries = req.maxRetries() > 0 ? req.maxRetries() : 5;
        jdbcTemplate.update("""
                INSERT INTO platform.webhook_subscription (
                    id, subscription_key, class_name, event_name, target_url,
                    signing_secret_enc, timeout_ms, max_retries, is_active, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?)
                ON CONFLICT (subscription_key) DO UPDATE SET
                    class_name = EXCLUDED.class_name,
                    event_name = EXCLUDED.event_name,
                    target_url = EXCLUDED.target_url,
                    signing_secret_enc = EXCLUDED.signing_secret_enc,
                    timeout_ms = EXCLUDED.timeout_ms,
                    max_retries = EXCLUDED.max_retries,
                    is_active = TRUE
                """,
                id,
                req.subscriptionKey(),
                req.className(),
                req.eventName(),
                req.targetUrl(),
                req.signingSecretEnc(),
                timeoutMs,
                maxRetries,
                Timestamp.from(Instant.now())
        );
        return jdbcTemplate.queryForObject(
                "SELECT id FROM platform.webhook_subscription WHERE subscription_key = ?",
                UUID.class,
                req.subscriptionKey()
        );
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listDeadDispatches(int limit) {
        return jdbcTemplate.queryForList("""
                SELECT id, dispatch_type, channel, recipient, target_url, object_id,
                       event_name, retry_count, max_retries, last_error, created_at, updated_at
                FROM platform.outbound_dispatch
                WHERE status = 'DEAD'
                ORDER BY updated_at DESC
                LIMIT ?
                """, Math.min(Math.max(limit, 1), 200));
    }

    @Transactional
    public int replayDeadDispatch(long dispatchId) {
        return jdbcTemplate.update("""
                UPDATE platform.outbound_dispatch
                SET status = 'PENDING',
                    retry_count = 0,
                    next_attempt_at = NOW(),
                    last_error = NULL,
                    updated_at = NOW()
                WHERE id = ? AND status = 'DEAD'
                """, dispatchId);
    }
}
