package com.platform.bpm.app.web;

import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import com.platform.bpm.core.repo.ClassDefRepository;
import com.platform.bpm.core.schema.SchemaMerger;
import com.platform.bpm.core.security.AccessPolicyService;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.exposer.outbox.OutboxExposerWorker;
import com.platform.bpm.exposer.query.AdvancedWorklistService;
import com.platform.bpm.exposer.query.SavedFilterModels.GetNextWorkResult;
import com.platform.bpm.exposer.query.SavedFilterModels.SaveFilterRequest;
import com.platform.bpm.exposer.query.SavedFilterModels.SavedFilter;
import com.platform.bpm.exposer.query.SavedFilterService;
import com.platform.bpm.exposer.query.WorklistQueryService.PolicyBinding;
import com.platform.bpm.flowable.adapter.EngineLifecycleAdapter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/worklist")
public class WorklistController {

    private final AdvancedWorklistService worklistService;
    private final SavedFilterService savedFilterService;
    private final AccessPolicyService accessPolicyService;
    private final ClassDefRepository classDefRepo;
    private final SchemaMerger schemaMerger;
    private final EngineLifecycleAdapter lifecycleAdapter;
    private final UserContextExtractor userExtractor;
    private final TaskVariablesParser variablesParser;

    public WorklistController(
            AdvancedWorklistService worklistService,
            SavedFilterService savedFilterService,
            AccessPolicyService accessPolicyService,
            ClassDefRepository classDefRepo,
            SchemaMerger schemaMerger,
            EngineLifecycleAdapter lifecycleAdapter,
            UserContextExtractor userExtractor,
            TaskVariablesParser variablesParser) {
        this.worklistService = worklistService;
        this.savedFilterService = savedFilterService;
        this.accessPolicyService = accessPolicyService;
        this.classDefRepo = classDefRepo;
        this.schemaMerger = schemaMerger;
        this.lifecycleAdapter = lifecycleAdapter;
        this.userExtractor = userExtractor;
        this.variablesParser = variablesParser;
    }

    @GetMapping("/{className}")
    public List<Map<String, Object>> queryWorklist(
            @PathVariable String className,
            @RequestParam(required = false) UUID savedFilterId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            HttpServletRequest http) {

        UserContext user = userExtractor.extract(http);
        String tableName = OutboxExposerWorker.resolveFlatTableName(className);
        List<PolicyBinding> policies = loadPolicyBindings(className);
        SavedFilter filter = savedFilterId != null
                ? savedFilterService.getFilterForUser(savedFilterId, user)
                : null;
        Set<String> exposedCols = resolveExposedColumns(className);

        return worklistService.queryWorklist(tableName, user, policies, filter, exposedCols, limit, offset);
    }

    @PostMapping("/{className}/next")
    public GetNextWorkResult getNextWork(
            @PathVariable String className,
            @RequestParam(required = false) UUID savedFilterId,
            HttpServletRequest http) {

        UserContext user = userExtractor.extract(http);
        String tableName = OutboxExposerWorker.resolveFlatTableName(className);
        List<PolicyBinding> policies = loadPolicyBindings(className);
        SavedFilter filter = savedFilterId != null
                ? savedFilterService.getFilterForUser(savedFilterId, user)
                : null;
        Set<String> exposedCols = resolveExposedColumns(className);

        return worklistService.claimNextWork(tableName, user, policies, filter, exposedCols);
    }

    @GetMapping("/{className}/filters")
    public List<SavedFilter> listFilters(@PathVariable String className, HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        return savedFilterService.listFilters(className, user);
    }

    @PostMapping("/filters")
    public SavedFilter saveFilter(@RequestBody SaveFilterRequest req, HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        return savedFilterService.upsertFilter(req, user);
    }

    @DeleteMapping("/filters/{filterId}")
    public Map<String, Object> deleteFilter(@PathVariable UUID filterId, HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        int deleted = savedFilterService.deleteFilter(filterId, user);
        return Map.of("deleted", deleted > 0);
    }

    @PostMapping("/tasks/{taskId}/claim")
    public Map<String, Object> claimTask(@PathVariable String taskId, HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        lifecycleAdapter.claimTask(taskId, user.userId());
        return Map.of("taskId", taskId, "assignee", user.userId(), "status", "CLAIMED");
    }

    @PostMapping("/tasks/{taskId}/release")
    public Map<String, Object> releaseTask(@PathVariable String taskId) {
        lifecycleAdapter.releaseTask(taskId);
        return Map.of("taskId", taskId, "status", "RELEASED");
    }

    @PostMapping("/tasks/{taskId}/reassign")
    public Map<String, Object> reassignTask(
            @PathVariable String taskId,
            @RequestParam String assignee) {
        lifecycleAdapter.reassignTask(taskId, assignee);
        return Map.of("taskId", taskId, "assignee", assignee, "status", "REASSIGNED");
    }

    /**
     * Completes a BPMN/CMMN task. The variable payload is optional: clients that only send the
     * task id (no body, or a form-encoded body) are supported as well.
     */
    @PostMapping("/tasks/{taskId}/complete")
    public Map<String, Object> completeTask(
            @PathVariable String taskId,
            HttpServletRequest request) throws IOException {
        lifecycleAdapter.completeTask(taskId, variablesParser.parse(request));
        return Map.of("taskId", taskId, "status", "COMPLETED");
    }

    private List<PolicyBinding> loadPolicyBindings(String className) {
        return accessPolicyService.findPolicies(className, "READ").stream()
                .map(p -> new PolicyBinding(p.requiredRole(), p.conditionAst()))
                .toList();
    }

    private Set<String> resolveExposedColumns(String className) {
        return classDefRepo.findTopByClassNameAndStatusOrderByVersionDesc(className, ClassDefStatus.PUBLISHED)
                .map(def -> schemaMerger.merge(def.getClassName(), def.getVersion()).mergedExposeMapping().keySet())
                .orElse(Set.of());
    }
}
