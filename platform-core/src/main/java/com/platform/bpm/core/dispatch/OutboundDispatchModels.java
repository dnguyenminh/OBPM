package com.platform.bpm.core.dispatch;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

public final class OutboundDispatchModels {

    private OutboundDispatchModels() {
    }

    public enum DispatchType {
        NOTIFICATION,
        WEBHOOK
    }

    public record DispatchTask(
            long id,
            DispatchType dispatchType,
            String channel,
            String recipient,
            String targetUrl,
            UUID objectId,
            String eventName,
            JsonNode payload,
            int retryCount,
            int maxRetries,
            String traceparent
    ) {
    }

    public record WebhookTarget(
            String subscriptionKey,
            String targetUrl,
            String signingSecret,
            int timeoutMs,
            int maxRetries
    ) {
    }

    public record EnqueueNotificationCommand(
            String channel,
            String recipient,
            UUID objectId,
            String eventName,
            JsonNode payload,
            Instant nextAttemptAt
    ) {
    }

    public record RegisterWebhookRequest(
            String subscriptionKey,
            String className,
            String eventName,
            String targetUrl,
            String signingSecretEnc,
            int timeoutMs,
            int maxRetries
    ) {
    }
}
