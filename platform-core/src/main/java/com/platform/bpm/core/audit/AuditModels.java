package com.platform.bpm.core.audit;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public final class AuditModels {

    private AuditModels() {
    }

    public enum AuditMode {
        FULL,
        MASKED,
        EXCLUDED
    }

    public record AuditPolicy(
            Map<String, AuditMode> fieldModes,
            Map<String, String> metadata
    ) {
        public static final AuditPolicy DEFAULT = new AuditPolicy(Map.of(), Map.of());

        public AuditPolicy {
            fieldModes = fieldModes != null ? Map.copyOf(fieldModes) : Map.of();
            metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
        }

        public AuditMode modeForPath(String jsonPath) {
            return fieldModes.getOrDefault(jsonPath, AuditMode.FULL);
        }
    }

    public record AuditContext(
            String actorId,
            String actorRole,
            String actionType,
            String taskId,
            String reason,
            String correlationId
    ) {
        public static final ScopedValue<AuditContext> CURRENT = ScopedValue.newInstance();
    }

    public record FieldDelta(
            String path,
            Object before,
            Object after,
            String changeType
    ) {
    }

    public record AuditRecord(
            UUID id,
            UUID objectId,
            String className,
            int schemaVersion,
            String actionType,
            String actorId,
            String actorRole,
            String taskId,
            String reason,
            String correlationId,
            JsonNode deltaJson,
            Instant createdAt
    ) {
    }
}
