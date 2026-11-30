package com.platform.bpm.exposer.outbox;

import com.platform.bpm.core.tracing.TraceContextHelper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Transaction-scoped Outbox coalescing buffer.
 * Multiple mutations to the same {@code objectId} within a single transaction are deduplicated
 * and flushed atomically in {@code beforeCommit} as a single {@code PENDING} row in {@code platform.outbox_event}.
 */
@Component
public class OutboxCoalescingBuffer {

    private static final Object TX_BUFFER_KEY = new Object();

    public record CoalescedEntry(
            UUID objectId,
            String className,
            String caseInstanceId,
            String eventType,
            String traceparent
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final TraceContextHelper traceHelper;

    public OutboxCoalescingBuffer(JdbcTemplate jdbcTemplate, TraceContextHelper traceHelper) {
        this.jdbcTemplate = jdbcTemplate;
        this.traceHelper = traceHelper;
    }

    public void enqueue(UUID objectId, String className, String caseInstanceId) {
        enqueue(objectId, className, caseInstanceId, "OBJECT_CHANGED");
    }

    public void enqueue(UUID objectId, String className, String caseInstanceId, String eventType) {
        if (objectId == null) {
            return;
        }
        String traceparent = traceHelper.currentTraceparent();
        CoalescedEntry entry = new CoalescedEntry(objectId, className, caseInstanceId, eventType, traceparent);

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            persistEntry(entry);
            return;
        }

        Map<UUID, CoalescedEntry> buffer = getOrCreateBuffer();
        buffer.put(objectId, entry);
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, CoalescedEntry> getOrCreateBuffer() {
        Map<UUID, CoalescedEntry> existing =
                (Map<UUID, CoalescedEntry>) TransactionSynchronizationManager.getResource(TX_BUFFER_KEY);
        if (existing != null) {
            return existing;
        }

        Map<UUID, CoalescedEntry> created = new LinkedHashMap<>();
        TransactionSynchronizationManager.bindResource(TX_BUFFER_KEY, created);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (readOnly) {
                    return;
                }
                for (CoalescedEntry entry : created.values()) {
                    persistEntry(entry);
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (TransactionSynchronizationManager.hasResource(TX_BUFFER_KEY)) {
                    TransactionSynchronizationManager.unbindResource(TX_BUFFER_KEY);
                }
            }
        });
        return created;
    }

    private void persistEntry(CoalescedEntry entry) {
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO platform.outbox_event (
                    object_id, class_name, case_instance_id, event_type,
                    status, retry_count, next_attempt_at, traceparent, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?)
                """,
                entry.objectId(),
                entry.className(),
                entry.caseInstanceId(),
                entry.eventType(),
                Timestamp.from(now),
                entry.traceparent(),
                Timestamp.from(now),
                Timestamp.from(now)
        );
    }
}
