package com.platform.bpm.core.audit;

import com.platform.bpm.core.audit.AuditModels.AuditContext;
import com.platform.bpm.core.audit.AuditModels.AuditMode;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.audit.AuditModels.AuditRecord;
import com.platform.bpm.core.audit.AuditModels.FieldDelta;
import com.platform.bpm.core.entity.ObjInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Computes field-level JSON deltas between before/after payloads, applies AuditPolicy masking/exclusion
 * (e.g. masking nationalId / PII), and appends immutable rows to platform.audit_log.
 */
@Service
public class AuditService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public AuditService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDiff(ObjInstance entity, JsonNode oldPayload, JsonNode newPayload, AuditPolicy policy) {
        AuditPolicy effectivePolicy = policy != null ? policy : AuditPolicy.DEFAULT;
        List<FieldDelta> deltas = computeDeltas("$", oldPayload, newPayload, effectivePolicy);

        AuditContext ctx = AuditContext.CURRENT.isBound()
                ? AuditContext.CURRENT.get()
                : new AuditContext("SYSTEM", "SYSTEM", "UPDATE", null, null, null);

        UUID auditId = UUID.randomUUID();
        Instant now = Instant.now();
        String deltaJson = objectMapper.writeValueAsString(deltas);

        jdbcTemplate.update("""
                INSERT INTO platform.audit_log (
                    id, object_id, class_name, schema_version, action_type,
                    actor_id, actor_role, task_id, reason, correlation_id,
                    delta_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """,
                auditId,
                entity.getId(),
                entity.getClassName(),
                entity.getSchemaVersion(),
                ctx.actionType(),
                ctx.actorId(),
                ctx.actorRole(),
                ctx.taskId(),
                ctx.reason(),
                ctx.correlationId(),
                deltaJson,
                Timestamp.from(now)
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordAction(ObjInstance entity, String actionType, Map<String, Object> details) {
        AuditContext ctx = AuditContext.CURRENT.isBound()
                ? AuditContext.CURRENT.get()
                : new AuditContext("SYSTEM", "SYSTEM", actionType, null, null, null);

        String resolvedAction = (ctx.actionType() != null && !ctx.actionType().isBlank())
                ? ctx.actionType()
                : actionType;

        String deltaJson = objectMapper.writeValueAsString(details != null ? details : Map.of());
        jdbcTemplate.update("""
                INSERT INTO platform.audit_log (
                    id, object_id, class_name, schema_version, action_type,
                    actor_id, actor_role, task_id, reason, correlation_id,
                    delta_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """,
                UUID.randomUUID(),
                entity.getId(),
                entity.getClassName(),
                entity.getSchemaVersion(),
                resolvedAction,
                ctx.actorId(),
                ctx.actorRole(),
                ctx.taskId(),
                ctx.reason(),
                ctx.correlationId(),
                deltaJson,
                Timestamp.from(Instant.now())
        );
    }

    @Transactional(readOnly = true)
    public List<AuditRecord> listHistory(UUID objectId) {
        return jdbcTemplate.query("""
                SELECT id, object_id, class_name, schema_version, action_type,
                       actor_id, actor_role, task_id, reason, correlation_id,
                       delta_json, created_at
                FROM platform.audit_log
                WHERE object_id = ?
                ORDER BY created_at DESC
                """, this::mapRow, objectId);
    }

    public List<FieldDelta> computeDeltas(String basePath, JsonNode oldNode, JsonNode newNode, AuditPolicy policy) {
        List<FieldDelta> deltas = new ArrayList<>();
        diffRecursive(basePath, oldNode, newNode, policy, deltas);
        return deltas;
    }

    private void diffRecursive(
            String path,
            JsonNode oldNode,
            JsonNode newNode,
            AuditPolicy policy,
            List<FieldDelta> deltas) {

        AuditMode mode = policy.modeForPath(path);
        if (mode == AuditMode.EXCLUDED) {
            return;
        }

        boolean oldMissing = oldNode == null || oldNode.isMissingNode() || oldNode.isNull();
        boolean newMissing = newNode == null || newNode.isMissingNode() || newNode.isNull();

        if (oldMissing && newMissing) {
            return;
        }

        if (!oldMissing && !newMissing && oldNode.isObject() && newNode.isObject()) {
            Set<String> keys = new LinkedHashSet<>();
            oldNode.properties().forEach(e -> keys.add(e.getKey()));
            newNode.properties().forEach(e -> keys.add(e.getKey()));
            for (String key : keys) {
                diffRecursive(path + "." + key, oldNode.get(key), newNode.get(key), policy, deltas);
            }
            return;
        }

        if (oldMissing && newNode.isObject()) {
            for (Map.Entry<String, JsonNode> entry : newNode.properties()) {
                diffRecursive(path + "." + entry.getKey(), null, entry.getValue(), policy, deltas);
            }
            return;
        }

        if (newMissing && oldNode.isObject()) {
            for (Map.Entry<String, JsonNode> entry : oldNode.properties()) {
                diffRecursive(path + "." + entry.getKey(), entry.getValue(), null, policy, deltas);
            }
            return;
        }

        if (Objects.equals(oldNode, newNode)) {
            return;
        }

        String changeType = oldMissing ? "ADDED" : (newMissing ? "REMOVED" : "MODIFIED");
        Object beforeVal = oldMissing ? null : sanitizeValue(oldNode, mode);
        Object afterVal = newMissing ? null : sanitizeValue(newNode, mode);
        deltas.add(new FieldDelta(path, beforeVal, afterVal, changeType));
    }

    private Object sanitizeValue(JsonNode node, AuditMode mode) {
        if (mode == AuditMode.MASKED) {
            String raw = node.isString() ? node.asString() : node.toString();
            if (raw.length() <= 4) {
                return "****";
            }
            return "*".repeat(raw.length() - 4) + raw.substring(raw.length() - 4);
        }
        return objectMapper.treeToValue(node, Object.class);
    }

    private AuditRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawDelta = rs.getString("delta_json");
        JsonNode deltaNode = rawDelta != null ? objectMapper.readTree(rawDelta) : objectMapper.createArrayNode();
        return new AuditRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("object_id", UUID.class),
                rs.getString("class_name"),
                rs.getInt("schema_version"),
                rs.getString("action_type"),
                rs.getString("actor_id"),
                rs.getString("actor_role"),
                rs.getString("task_id"),
                rs.getString("reason"),
                rs.getString("correlation_id"),
                deltaNode,
                rs.getTimestamp("created_at").toInstant()
        );
    }
}
