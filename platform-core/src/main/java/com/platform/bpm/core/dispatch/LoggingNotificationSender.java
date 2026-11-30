package com.platform.bpm.core.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Fallback channel sender for EMAIL / SLACK / TEAMS / PUSH notifications.
 * Replace or supersede with dedicated SMTP/Chat adapters via Spring bean ordering when integrating external providers.
 */
@Component
public class LoggingNotificationSender implements NotificationSenderPort {

    private static final Logger log = LoggerFactory.getLogger(LoggingNotificationSender.class);
    private static final Set<String> CHANNELS = Set.of("EMAIL", "SLACK", "TEAMS", "PUSH");

    @Override
    public boolean supports(String channel) {
        return channel != null && CHANNELS.contains(channel.toUpperCase());
    }

    @Override
    public void send(String recipient, String eventName, JsonNode payload) {
        log.info("Dispatched notification recipient={}, eventName={}, payload={}", recipient, eventName, payload);
    }
}
