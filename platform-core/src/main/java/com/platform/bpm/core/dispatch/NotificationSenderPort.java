package com.platform.bpm.core.dispatch;

import tools.jackson.databind.JsonNode;

public interface NotificationSenderPort {

    boolean supports(String channel);

    void send(String recipient, String eventName, JsonNode payload);
}
