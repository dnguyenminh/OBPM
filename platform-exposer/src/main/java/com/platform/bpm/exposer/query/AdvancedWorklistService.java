package com.platform.bpm.exposer.query;

import com.platform.bpm.core.security.ConditionNode;
import com.platform.bpm.core.security.SqlPolicyCompiler;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.exposer.outbox.OutboxCoalescingBuffer;
import com.platform.bpm.exposer.query.SavedFilterModels.GetNextWorkResult;
import com.platform.bpm.exposer.query.SavedFilterModels.SavedFilter;
import com.platform.bpm.exposer.query.WorklistQueryService.PolicyBinding;
import org.flowable.cmmn.api.CmmnTaskService;
import org.flowable.common.engine.api.FlowableOptimisticLockingException;
import org.flowable.common.engine.api.FlowableTaskAlreadyClaimedException;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Advanced Enterprise Worklist Service combining RBAC/ABAC policy boundaries,
 * user/role Saved Filters (strictly AND-narrowed), whitelisted sorting,
 * and race-safe atomic "Get Next Work" across both BPMN and CMMN tasks.
 */
@Service
public class AdvancedWorklistService {

    private static final Logger log = LoggerFactory.getLogger(AdvancedWorklistService.class);
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");
    private static final Set<String> BASE_SORT_COLUMNS = Set.of(
            "urgency_score", "next_sla_deadline", "updated_at", "loan_amount"
    );

    private final NamedParameterJdbcTemplate namedJdbc;
    private final SqlPolicyCompiler sqlCompiler;
    private final WorklistQueryService baseWorklistService;
    private final OutboxCoalescingBuffer outboxBuffer;
    private final ObjectProvider<TaskService> bpmnTaskServiceProvider;
    private final ObjectProvider<CmmnTaskService> cmmnTaskServiceProvider;

    public AdvancedWorklistService(
            NamedParameterJdbcTemplate namedJdbc,
            SqlPolicyCompiler sqlCompiler,
            WorklistQueryService baseWorklistService,
            OutboxCoalescingBuffer outboxBuffer,
            ObjectProvider<TaskService> bpmnTaskServiceProvider,
            ObjectProvider<CmmnTaskService> cmmnTaskServiceProvider) {
        this.namedJdbc = namedJdbc;
        this.sqlCompiler = sqlCompiler;
        this.baseWorklistService = baseWorklistService;
        this.outboxBuffer = outboxBuffer;
        this.bpmnTaskServiceProvider = bpmnTaskServiceProvider;
        this.cmmnTaskServiceProvider = cmmnTaskServiceProvider;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> queryWorklist(
            String tableName,
            UserContext user,
            List<PolicyBinding> policies,
            SavedFilter savedFilter,
            Set<String> exposedColumns,
            int limit,
            int offset) {

        validateIdentifier(tableName);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("userId", user.userId())
                .addValue("limit", Math.min(Math.max(limit, 1), 200))
                .addValue("offset", Math.max(offset, 0));

        String rbacAbacClause = baseWorklistService.buildRbacAbacClause(user, policies, params);
        String filterClause = buildOptionalFilterClause(
                savedFilter != null ? savedFilter.filterAst() : null, user, params);
        String orderByClause = buildOrderByClause(savedFilter, exposedColumns);

        String sql = """
                SELECT *
                FROM platform.%s
                WHERE case_state = 'ACTIVE'
                  AND (%s)
                  AND (%s)
                %s
                LIMIT :limit OFFSET :offset
                """.formatted(tableName, rbacAbacClause, filterClause, orderByClause);

        return namedJdbc.query(sql, params, WorklistRowMapper.INSTANCE);
    }

    @Transactional
    public GetNextWorkResult claimNextWork(
            String tableName,
            UserContext user,
            List<PolicyBinding> policies,
            SavedFilter savedFilter,
            Set<String> exposedColumns) {

        validateIdentifier(tableName);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("userId", user.userId())
                .addValue("candidateLimit", 5);

        String rbacAbacClause = baseWorklistService.buildRbacAbacClause(user, policies, params);
        String filterClause = buildOptionalFilterClause(
                savedFilter != null ? savedFilter.filterAst() : null, user, params);
        String orderByClause = buildOrderByClause(savedFilter, exposedColumns);

        String sql = """
                SELECT object_id, class_name, case_instance_id
                FROM platform.%s
                WHERE case_state = 'ACTIVE'
                  AND COALESCE(cardinality(active_assignees), 0) = 0
                  AND (%s)
                  AND (%s)
                %s
                LIMIT :candidateLimit
                """.formatted(tableName, rbacAbacClause, filterClause, orderByClause);

        List<Map<String, Object>> candidates = namedJdbc.query(sql, params, WorklistRowMapper.INSTANCE);
        if (candidates.isEmpty()) {
            return new GetNextWorkResult(false, null, null, "No eligible unclaimed work found.");
        }

        TaskService bpmnTaskService = bpmnTaskServiceProvider.getIfAvailable();
        CmmnTaskService cmmnTaskService = cmmnTaskServiceProvider.getIfAvailable();

        for (Map<String, Object> row : candidates) {
            UUID objectId = (UUID) row.get("object_id");
            String className = (String) row.get("class_name");
            String caseInstanceId = (String) row.get("case_instance_id");

            if (bpmnTaskService != null) {
                List<Task> bpmnTasks = bpmnTaskService.createTaskQuery()
                        .processInstanceBusinessKey(objectId.toString())
                        .taskUnassigned()
                        .list();
                for (Task task : bpmnTasks) {
                    try {
                        bpmnTaskService.claim(task.getId(), user.userId());
                        outboxBuffer.enqueue(objectId, className, caseInstanceId, "TASK_ASSIGNED");
                        log.info("User={} claimed BPMN taskId={} for objectId={}",
                                user.userId(), task.getId(), objectId);
                        return new GetNextWorkResult(true, task.getId(), objectId, "Claimed successfully.");
                    } catch (FlowableOptimisticLockingException | FlowableTaskAlreadyClaimedException ex) {
                        log.debug("BPMN task {} already claimed concurrently, trying next candidate", task.getId());
                    }
                }
            }

            if (cmmnTaskService != null && caseInstanceId != null && !caseInstanceId.isBlank()) {
                List<Task> cmmnTasks = cmmnTaskService.createTaskQuery()
                        .caseInstanceId(caseInstanceId)
                        .taskUnassigned()
                        .list();
                for (Task task : cmmnTasks) {
                    try {
                        cmmnTaskService.claim(task.getId(), user.userId());
                        outboxBuffer.enqueue(objectId, className, caseInstanceId, "TASK_ASSIGNED");
                        log.info("User={} claimed CMMN taskId={} for objectId={}",
                                user.userId(), task.getId(), objectId);
                        return new GetNextWorkResult(true, task.getId(), objectId, "Claimed successfully.");
                    } catch (FlowableOptimisticLockingException | FlowableTaskAlreadyClaimedException ex) {
                        log.debug("CMMN task {} already claimed concurrently, trying next candidate", task.getId());
                    }
                }
            }
        }

        return new GetNextWorkResult(false, null, null, "Candidates were claimed by other users; please retry.");
    }

    private String buildOptionalFilterClause(ConditionNode filterAst, UserContext user, MapSqlParameterSource params) {
        if (filterAst == null) {
            return "1=1";
        }
        var compiled = sqlCompiler.compile(filterAst, user);
        compiled.mergeInto(params);
        return compiled.whereClause();
    }

    String buildOrderByClause(SavedFilter filter, Set<String> exposedColumns) {
        String col = (filter != null && filter.sortBy() != null && !filter.sortBy().isBlank())
                ? filter.sortBy().trim()
                : "urgency_score";
        String dir = (filter != null && "ASC".equalsIgnoreCase(filter.sortDir())) ? "ASC" : "DESC";

        boolean allowed = BASE_SORT_COLUMNS.contains(col)
                || (exposedColumns != null && exposedColumns.contains(col));
        if (!allowed || !SAFE_IDENT.matcher(col).matches()) {
            col = "urgency_score";
            dir = "DESC";
        }

        if ("next_sla_deadline".equals(col)) {
            return "ORDER BY next_sla_deadline %s NULLS LAST, urgency_score DESC, updated_at ASC".formatted(dir);
        }
        if ("urgency_score".equals(col)) {
            return "ORDER BY urgency_score %s, next_sla_deadline ASC NULLS LAST, updated_at ASC".formatted(dir);
        }
        return "ORDER BY %s %s, updated_at DESC".formatted(col, dir);
    }

    private void validateIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENT.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe identifier: " + identifier);
        }
    }
}
