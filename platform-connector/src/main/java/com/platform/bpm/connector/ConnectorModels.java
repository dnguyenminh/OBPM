package com.platform.bpm.connector;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public final class ConnectorModels {

    private ConnectorModels() {
    }

    public record ConnectorEnvConfig(
            UUID id,
            String connectorKey,
            String envName,
            String baseUrl,
            String authType,
            String authSecretEnc,
            int timeoutMs,
            int maxRetries,
            Map<String, String> defaultHeaders,
            boolean active
    ) {
    }

    public record ConnectorRequest(
            String connectorKey,
            String envName,
            String httpMethod,
            String path,
            String idempotencyKey,
            UUID objectId,
            JsonNode body,
            Map<String, String> headers
    ) {
    }

    public record ConnectorResponse(
            int statusCode,
            JsonNode body,
            String idempotencyKey
    ) {
    }

    public record DeadletterRecord(
            UUID id,
            String connectorKey,
            String envName,
            String idempotencyKey,
            UUID objectId,
            String httpMethod,
            String path,
            JsonNode requestPayload,
            String lastError,
            String status,
            Instant createdAt
    ) {
    }
}
