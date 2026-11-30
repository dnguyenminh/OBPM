package com.platform.bpm.exposer.query;

import com.platform.bpm.core.security.ConditionNode;
import com.platform.bpm.core.security.SqlPolicyCompiler;
import com.platform.bpm.core.security.UserContext;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Base Worklist Query Service over flat Read Model tables ({@code platform.idx_*})
 * enforcing RBAC + ABAC SQL predicates via {@link SqlPolicyCompiler}.
 */
@Service
public class WorklistQueryService {

    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");

    public record PolicyBinding(
            String requiredRole,
            ConditionNode conditionAst
    ) {
    }

    private final NamedParameterJdbcTemplate namedJdbc;
    private final SqlPolicyCompiler sqlCompiler;

    public WorklistQueryService(
            NamedParameterJdbcTemplate namedJdbc,
            SqlPolicyCompiler sqlCompiler) {
        this.namedJdbc = namedJdbc;
        this.sqlCompiler = sqlCompiler;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> queryWorklist(
            String tableName,
            UserContext user,
            List<PolicyBinding> policies,
            int limit,
            int offset) {

        validateIdentifier(tableName);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("userId", user.userId())
                .addValue("limit", Math.min(Math.max(limit, 1), 200))
                .addValue("offset", Math.max(offset, 0));

        String rbacAbacClause = buildRbacAbacClause(user, policies, params);

        String sql = """
                SELECT *
                FROM platform.%s
                WHERE case_state = 'ACTIVE'
                  AND (%s)
                ORDER BY urgency_score DESC, next_sla_deadline ASC NULLS LAST, updated_at DESC
                LIMIT :limit OFFSET :offset
                """.formatted(tableName, rbacAbacClause);

        return namedJdbc.query(sql, params, WorklistRowMapper.INSTANCE);
    }

    String buildRbacAbacClause(UserContext user, List<PolicyBinding> policies, MapSqlParameterSource params) {
        List<String> branches = new ArrayList<>();
        branches.add(":userId = ANY(active_assignees)");

        if (user.hasRole("ADMIN")) {
            branches.add("1=1");
        } else if (policies != null) {
            int roleIdx = 0;
            for (PolicyBinding policy : policies) {
                if (user.roles().contains(policy.requiredRole())) {
                    var compiled = sqlCompiler.compile(policy.conditionAst(), user);
                    String roleParam = "role_" + (roleIdx++);
                    params.addValue(roleParam, policy.requiredRole());
                    compiled.mergeInto(params);
                    branches.add("(:%s = ANY(active_candidate_groups) AND (%s))"
                            .formatted(roleParam, compiled.whereClause()));
                }
            }
        }
        return String.join(" OR ", branches);
    }

    private void validateIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENT.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe identifier: " + identifier);
        }
    }
}
