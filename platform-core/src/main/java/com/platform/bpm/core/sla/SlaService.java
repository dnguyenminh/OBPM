package com.platform.bpm.core.sla;

import com.platform.bpm.core.dispatch.OutboundDispatchModels.EnqueueNotificationCommand;
import com.platform.bpm.core.dispatch.OutboundDispatchService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages object/case SLA timers synchronized with Case lifecycle (start, pause, resume, complete, cancel)
 * and calculates {@code urgency_score} and {@code next_sla_deadline} for Worklist prioritization.
 */
@Service
public class SlaService {

    public record SlaSnapshot(int urgencyScore, Instant nextDeadline) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final BusinessCalendarService calendarService;
    private final OutboundDispatchService dispatchService;
    private final ObjectMapper objectMapper;

    public SlaService(
            JdbcTemplate jdbcTemplate,
            BusinessCalendarService calendarService,
            OutboundDispatchService dispatchService,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.calendarService = calendarService;
        this.dispatchService = dispatchService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public UUID startSla(UUID objectId, String className, String slaName, Duration targetDuration, int baseUrgency) {
        Instant now = Instant.now();
        Instant deadline = calendarService.addBusinessDuration(now, targetDuration);
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO platform.sla_instance (
                    id, object_id, class_name, sla_name, status, base_urgency,
                    started_at, deadline_at, remaining_seconds, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?)
                """,
                id,
                objectId,
                className,
                slaName,
                baseUrgency,
                Timestamp.from(now),
                Timestamp.from(deadline),
                targetDuration.toSeconds(),
                Timestamp.from(now),
                Timestamp.from(now)
        );
        return id;
    }

    @Transactional
    public void pauseActiveSlas(UUID objectId) {
        Instant now = Instant.now();
        jdbcTemplate.update("""
                UPDATE platform.sla_instance
                SET status = 'PAUSED',
                    paused_at = ?,
                    remaining_seconds = GREATEST(0, EXTRACT(EPOCH FROM (deadline_at - ?))::bigint),
                    updated_at = ?
                WHERE object_id = ? AND status = 'ACTIVE'
                """, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), objectId);
    }

    @Transactional
    public void resumePausedSlas(UUID objectId) {
        List<Map<String, Object>> paused = jdbcTemplate.queryForList("""
                SELECT id, remaining_seconds
                FROM platform.sla_instance
                WHERE object_id = ? AND status = 'PAUSED'
                """, objectId);

        Instant now = Instant.now();
        for (Map<String, Object> row : paused) {
            UUID slaId = (UUID) row.get("id");
            long remainingSec = ((Number) row.get("remaining_seconds")).longValue();
            Instant newDeadline = calendarService.addBusinessDuration(now, Duration.ofSeconds(Math.max(0, remainingSec)));
            jdbcTemplate.update("""
                    UPDATE platform.sla_instance
                    SET status = 'ACTIVE',
                        paused_at = NULL,
                        deadline_at = ?,
                        updated_at = ?
                    WHERE id = ?
                    """, Timestamp.from(newDeadline), Timestamp.from(now), slaId);
        }
    }

    @Transactional
    public void cancelActiveSlas(UUID objectId) {
        jdbcTemplate.update("""
                UPDATE platform.sla_instance
                SET status = 'CANCELLED', updated_at = NOW()
                WHERE object_id = ? AND status IN ('ACTIVE', 'PAUSED')
                """, objectId);
    }

    @Transactional
    public void completeActiveSlas(UUID objectId) {
        jdbcTemplate.update("""
                UPDATE platform.sla_instance
                SET status = 'COMPLETED', updated_at = NOW()
                WHERE object_id = ? AND status IN ('ACTIVE', 'PAUSED')
                """, objectId);
    }

    @Transactional(readOnly = true)
    public SlaSnapshot computeSnapshot(UUID objectId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT base_urgency, deadline_at, status
                FROM platform.sla_instance
                WHERE object_id = ? AND status IN ('ACTIVE', 'BREACHED')
                ORDER BY deadline_at ASC
                LIMIT 1
                """, objectId);

        if (rows.isEmpty()) {
            return new SlaSnapshot(10, null);
        }

        Map<String, Object> row = rows.getFirst();
        int baseUrgency = ((Number) row.get("base_urgency")).intValue();
        Timestamp ts = (Timestamp) row.get("deadline_at");
        Instant deadline = ts != null ? ts.toInstant() : null;

        int urgency = computeUrgencyScore(baseUrgency, deadline, Instant.now());
        return new SlaSnapshot(urgency, deadline);
    }

    public int computeUrgencyScore(int baseUrgency, Instant deadline, Instant now) {
        if (deadline == null) {
            return baseUrgency;
        }
        long minutesUntilDeadline = Duration.between(now, deadline).toMinutes();
        if (minutesUntilDeadline <= 0) {
            // Breached: boost above 100 scaled by overdue hours
            long overdueHours = Math.min(50, Math.abs(minutesUntilDeadline) / 60 + 1);
            return (int) Math.max(100, baseUrgency + 80 + overdueHours);
        }
        if (minutesUntilDeadline <= 60) {
            return Math.min(99, baseUrgency + 60);
        }
        if (minutesUntilDeadline <= 240) {
            return Math.min(90, baseUrgency + 35);
        }
        if (minutesUntilDeadline <= 1440) {
            return Math.min(75, baseUrgency + 15);
        }
        return baseUrgency;
    }

    @Transactional
    public int detectAndEscalateBreaches(String escalationRecipient) {
        List<Map<String, Object>> breached = jdbcTemplate.queryForList("""
                UPDATE platform.sla_instance
                SET status = 'BREACHED', updated_at = NOW()
                WHERE status = 'ACTIVE' AND deadline_at <= NOW()
                RETURNING id, object_id, class_name, sla_name, deadline_at
                """);

        for (Map<String, Object> row : breached) {
            UUID objectId = (UUID) row.get("object_id");
            String className = (String) row.get("class_name");
            String slaName = (String) row.get("sla_name");
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("slaId", String.valueOf(row.get("id")));
            payload.put("objectId", objectId.toString());
            payload.put("className", className);
            payload.put("slaName", slaName);
            payload.put("deadlineAt", Optional.ofNullable(row.get("deadline_at")).map(Object::toString).orElse(""));

            dispatchService.enqueueNotification(new EnqueueNotificationCommand(
                    "IN_APP",
                    escalationRecipient,
                    objectId,
                    "SLA_BREACHED",
                    payload,
                    Instant.now()
            ));
            dispatchService.enqueueWebhooksForEvent(className, "SLA_BREACHED", objectId, payload);
        }
        return breached.size();
    }
}
