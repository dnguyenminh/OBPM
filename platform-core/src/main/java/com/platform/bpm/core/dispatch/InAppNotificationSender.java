package com.platform.bpm.core.dispatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Component
public class InAppNotificationSender implements NotificationSenderPort {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public InAppNotificationSender(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(String channel) {
        return "IN_APP".equalsIgnoreCase(channel);
    }

    @Override
    public void send(String recipient, String eventName, JsonNode payload) {
        String json = objectMapper.writeValueAsString(payload);
        jdbcTemplate.update("""
                INSERT INTO platform.in_app_notification (id, recipient_user_id, event_name, payload, is_read, created_at)
                VALUES (?, ?, ?, ?::jsonb, FALSE, ?)
                """,
                UUID.randomUUID(),
                recipient,
                eventName,
                json,
                Timestamp.from(Instant.now())
        );
    }
}
