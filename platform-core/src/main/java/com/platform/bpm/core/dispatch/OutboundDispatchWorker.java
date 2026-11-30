package com.platform.bpm.core.dispatch;

import com.platform.bpm.core.dispatch.OutboundDispatchModels.DispatchTask;
import com.platform.bpm.core.dispatch.OutboundDispatchModels.DispatchType;
import com.platform.bpm.core.tracing.TraceContextHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Claims due outbound notifications and webhooks via {@code FOR UPDATE SKIP LOCKED},
 * executes deliveries concurrently on Java 21 Virtual Threads bounded by a Semaphore,
 * signs webhook payloads with HMAC-SHA256, and handles exponential backoff / DEAD lettering.
 */
@Component
public class OutboundDispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboundDispatchWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper;
    private final RestClient.Builder restClientBuilder;
    private final List<NotificationSenderPort> notificationSenders;
    private final SecretResolverPort secretResolver;
    private final TraceContextHelper traceHelper;
    private final Semaphore concurrencyPermit;
    private final boolean enabled;

    public OutboundDispatchWorker(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate txTemplate,
            ObjectMapper objectMapper,
            RestClient.Builder restClientBuilder,
            List<NotificationSenderPort> notificationSenders,
            SecretResolverPort secretResolver,
            TraceContextHelper traceHelper,
            @Value("${platform.dispatch.max-concurrency:12}") int maxConcurrency,
            @Value("${platform.dispatch.worker-enabled:true}") boolean enabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = txTemplate;
        this.objectMapper = objectMapper;
        this.restClientBuilder = restClientBuilder;
        this.notificationSenders = notificationSenders;
        this.secretResolver = secretResolver;
        this.traceHelper = traceHelper;
        this.concurrencyPermit = new Semaphore(Math.max(1, maxConcurrency));
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${platform.dispatch.poll-interval-ms:500}")
    public void pollAndDispatch() {
        if (!enabled) {
            return;
        }
        dispatchOnce(100);
    }

    public int dispatchOnce(int batchLimit) {
        List<DispatchTask> batch = claimDueBatch(batchLimit);
        if (batch == null || batch.isEmpty()) {
            return 0;
        }

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (DispatchTask task : batch) {
                executor.submit(() -> traceHelper.runInChildSpan(
                        task.traceparent(),
                        "outbound.dispatch." + task.dispatchType().name().toLowerCase(),
                        Map.of(
                                "dispatch.id", String.valueOf(task.id()),
                                "event.name", task.eventName()
                        ),
                        () -> {
                            concurrencyPermit.acquireUninterruptibly();
                            try {
                                processSingle(task);
                            } finally {
                                concurrencyPermit.release();
                            }
                        }
                ));
            }
        }
        return batch.size();
    }

    @Scheduled(cron = "${platform.dispatch.purge-cron:0 0 3 * * *}")
    public int purgeOldSentDispatches() {
        if (!enabled) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        return jdbcTemplate.update("""
                DELETE FROM platform.outbound_dispatch
                WHERE status = 'SENT' AND updated_at < ?
                """, Timestamp.from(cutoff));
    }

    private List<DispatchTask> claimDueBatch(int limit) {
        String sql = """
                WITH due AS (
                    SELECT id
                    FROM platform.outbound_dispatch
                    WHERE status IN ('PENDING', 'FAILED')
                      AND next_attempt_at <= NOW()
                    ORDER BY next_attempt_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE platform.outbound_dispatch d
                SET status = 'PROCESSING', updated_at = NOW()
                FROM due
                WHERE d.id = due.id
                RETURNING d.id, d.dispatch_type, d.channel, d.recipient, d.target_url,
                          d.object_id, d.event_name, d.payload, d.retry_count,
                          d.max_retries, d.traceparent
                """;

        return txTemplate.execute(status -> jdbcTemplate.query(sql, (ResultSet rs, int rowNum) -> {
            JsonNode payloadNode = objectMapper.readTree(rs.getString("payload"));
            return new DispatchTask(
                    rs.getLong("id"),
                    DispatchType.valueOf(rs.getString("dispatch_type")),
                    rs.getString("channel"),
                    rs.getString("recipient"),
                    rs.getString("target_url"),
                    rs.getObject("object_id", UUID.class),
                    rs.getString("event_name"),
                    payloadNode,
                    rs.getInt("retry_count"),
                    rs.getInt("max_retries"),
                    rs.getString("traceparent")
            );
        }, limit));
    }

    private void processSingle(DispatchTask task) {
        try {
            if (task.dispatchType() == DispatchType.NOTIFICATION) {
                deliverNotification(task);
            } else {
                deliverWebhook(task);
            }
            markSent(task.id());
        } catch (Exception ex) {
            log.warn("Dispatch failed id={}, type={}, event={}, attempt={}/{}: {}",
                    task.id(), task.dispatchType(), task.eventName(),
                    task.retryCount() + 1, task.maxRetries(), ex.getMessage());
            scheduleRetryOrDead(task, ex.getMessage());
        }
    }

    private void deliverNotification(DispatchTask task) {
        NotificationSenderPort sender = notificationSenders.stream()
                .filter(s -> s.supports(task.channel()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported notification channel: " + task.channel()));
        sender.send(task.recipient(), task.eventName(), task.payload());
    }

    private void deliverWebhook(DispatchTask task) {
        String rawBody = objectMapper.writeValueAsString(task.payload());
        String timestampSec = String.valueOf(Instant.now().getEpochSecond());
        String secret = resolveSigningSecret(task.recipient());
        String signature = HmacSigner.sign(secret, timestampSec, rawBody);

        RestClient client = restClientBuilder.build();
        client.post()
                .uri(task.targetUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Event-Id", String.valueOf(task.id()))
                .header("X-Event-Name", task.eventName())
                .header("X-Timestamp", timestampSec)
                .header("X-Signature-HMAC-SHA256", signature)
                .header("Idempotency-Key", "wh-" + task.id())
                .header("traceparent", traceHelper.currentTraceparent())
                .body(rawBody)
                .retrieve()
                .onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new IllegalStateException("Webhook HTTP status " + res.getStatusCode().value());
                })
                .toBodilessEntity();
    }

    private String resolveSigningSecret(String subscriptionKey) {
        List<String> secrets = jdbcTemplate.queryForList("""
                SELECT signing_secret_enc
                FROM platform.webhook_subscription
                WHERE subscription_key = ?
                """, String.class, subscriptionKey);
        if (secrets.isEmpty()) {
            throw new IllegalStateException("Webhook subscription secret not found for key=" + subscriptionKey);
        }
        return secretResolver.resolve(secrets.getFirst());
    }

    private void markSent(long id) {
        jdbcTemplate.update("""
                UPDATE platform.outbound_dispatch
                SET status = 'SENT', updated_at = NOW(), last_error = NULL
                WHERE id = ?
                """, id);
    }

    private void scheduleRetryOrDead(DispatchTask task, String errorMessage) {
        int nextRetry = task.retryCount() + 1;
        String truncatedError = errorMessage != null && errorMessage.length() > 1000
                ? errorMessage.substring(0, 1000)
                : errorMessage;

        if (nextRetry >= task.maxRetries()) {
            jdbcTemplate.update("""
                    UPDATE platform.outbound_dispatch
                    SET status = 'DEAD', retry_count = ?, last_error = ?, updated_at = NOW()
                    WHERE id = ?
                    """, nextRetry, truncatedError, task.id());
            return;
        }

        long delaySeconds = (long) (10 * Math.pow(2, task.retryCount()));
        Instant nextAttempt = Instant.now().plusSeconds(delaySeconds);

        jdbcTemplate.update("""
                UPDATE platform.outbound_dispatch
                SET status = 'FAILED', retry_count = ?, next_attempt_at = ?,
                    last_error = ?, updated_at = NOW()
                WHERE id = ?
                """, nextRetry, Timestamp.from(nextAttempt), truncatedError, task.id());
    }
}
