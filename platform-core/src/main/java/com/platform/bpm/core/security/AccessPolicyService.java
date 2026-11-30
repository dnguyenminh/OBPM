package com.platform.bpm.core.security;

import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.schema.SchemaMerger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Loads RBAC/ABAC policy definitions from {@code platform.access_policy} and enforces
 * action-time PEP authorization against authoritative Write Model objects.
 */
@Service
public class AccessPolicyService {

    public record AccessPolicyRule(
            UUID id,
            String className,
            String action,
            String requiredRole,
            ConditionNode conditionAst
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final InMemoryPolicyEvaluator evaluator;
    private final SchemaMerger schemaMerger;

    public AccessPolicyService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            InMemoryPolicyEvaluator evaluator,
            SchemaMerger schemaMerger) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.evaluator = evaluator;
        this.schemaMerger = schemaMerger;
    }

    @Transactional(readOnly = true)
    public List<AccessPolicyRule> findPolicies(String className, String action) {
        return jdbcTemplate.query("""
                SELECT id, class_name, action, required_role, condition_ast
                FROM platform.access_policy
                WHERE class_name = ? AND action = ? AND is_active = TRUE
                """, this::mapRow, className, action);
    }

    @Transactional(readOnly = true)
    public boolean isAllowed(ObjInstance obj, String action, UserContext user) {
        if (user.hasRole("ADMIN") || user.hasRole("SYSTEM")) {
            return true;
        }
        List<AccessPolicyRule> rules = findPolicies(obj.getClassName(), action);
        if (rules.isEmpty()) {
            return false;
        }
        Map<String, String> exposeMapping = schemaMerger
                .merge(obj.getClassName(), obj.getSchemaVersion())
                .mergedExposeMapping();

        for (AccessPolicyRule rule : rules) {
            if (user.hasRole(rule.requiredRole())
                    && evaluator.evaluate(rule.conditionAst(), obj.getPayload(), user, exposeMapping)) {
                return true;
            }
        }
        return false;
    }

    @Transactional(readOnly = true)
    public void enforceActionAccess(ObjInstance obj, String action, UserContext user) {
        if (!isAllowed(obj, action, user)) {
            throw new AccessDeniedException(
                    "User '%s' is not authorized to perform '%s' on %s (%s)"
                            .formatted(user.userId(), action, obj.getClassName(), obj.getId())
            );
        }
    }

    private AccessPolicyRule mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawAst = rs.getString("condition_ast");
        ConditionNode ast = (rawAst == null || rawAst.isBlank())
                ? new ConditionNode.AlwaysTrue()
                : objectMapper.readValue(rawAst, ConditionNode.class);
        return new AccessPolicyRule(
                rs.getObject("id", UUID.class),
                rs.getString("class_name"),
                rs.getString("action"),
                rs.getString("required_role"),
                ast
        );
    }
}
