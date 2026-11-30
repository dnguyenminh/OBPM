package com.platform.bpm.flowable.adapter;

import org.flowable.cmmn.api.CmmnRuntimeService;
import org.flowable.cmmn.api.CmmnTaskService;
import org.flowable.engine.ProcessMigrationService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.migration.ProcessInstanceMigrationBuilder;
import org.flowable.engine.runtime.Execution;
import org.flowable.engine.runtime.ProcessInstance;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Flowable OSS 8.0.0 implementation of {@link EngineLifecycleAdapter} supporting both
 * BPMN 2.0 and CMMN 1.1 runtime engines.
 */
@Component
public class Flowable8LifecycleAdapter implements EngineLifecycleAdapter {

    public static final String CASE_SUSPENDED_VAR = "caseSuspended";

    private final RuntimeService runtimeService;
    private final CmmnRuntimeService cmmnRuntimeService;
    private final ProcessMigrationService processMigrationService;
    private final TaskService bpmnTaskService;
    private final CmmnTaskService cmmnTaskService;

    public Flowable8LifecycleAdapter(
            RuntimeService runtimeService,
            CmmnRuntimeService cmmnRuntimeService,
            ProcessMigrationService processMigrationService,
            TaskService bpmnTaskService,
            CmmnTaskService cmmnTaskService) {
        this.runtimeService = runtimeService;
        this.cmmnRuntimeService = cmmnRuntimeService;
        this.processMigrationService = processMigrationService;
        this.bpmnTaskService = bpmnTaskService;
        this.cmmnTaskService = cmmnTaskService;
    }

    @Override
    public String startCaseInstance(String caseDefinitionKey, String businessKey, Map<String, Object> variables) {
        return cmmnRuntimeService.createCaseInstanceBuilder()
                .caseDefinitionKey(caseDefinitionKey)
                .businessKey(businessKey)
                .variables(variables != null ? variables : Map.of())
                .start()
                .getId();
    }

    @Override
    public String startProcessInstance(String processDefinitionKey, String businessKey, Map<String, Object> variables) {
        return runtimeService.createProcessInstanceBuilder()
                .processDefinitionKey(processDefinitionKey)
                .businessKey(businessKey)
                .variables(variables != null ? variables : Map.of())
                .start()
                .getId();
    }

    @Override
    public void evaluateCaseCriteria(String caseInstanceId) {
        if (caseInstanceId != null && !caseInstanceId.isBlank()) {
            cmmnRuntimeService.evaluateCriteria(caseInstanceId);
        }
    }

    @Override
    public void deliverBpmnMessage(String businessKey, String messageName) {
        if (businessKey == null || businessKey.isBlank() || messageName == null || messageName.isBlank()) {
            return;
        }
        List<Execution> waitingExecutions = runtimeService.createExecutionQuery()
                .processInstanceBusinessKey(businessKey)
                .messageEventSubscriptionName(messageName)
                .list();

        for (Execution execution : waitingExecutions) {
            runtimeService.messageEventReceived(messageName, execution.getId());
        }
    }

    @Override
    public void suspendCaseInstance(String caseInstanceId) {
        if (caseInstanceId == null || caseInstanceId.isBlank()) {
            return;
        }
        // Flowable OSS CMMN tracks case suspension via case variable + suspending linked BPMN child processes
        cmmnRuntimeService.setVariable(caseInstanceId, CASE_SUSPENDED_VAR, Boolean.TRUE);
        List<ProcessInstance> linkedProcesses = runtimeService.createProcessInstanceQuery()
                .active()
                .variableValueEquals("parentCaseInstanceId", caseInstanceId)
                .list();
        for (ProcessInstance pi : linkedProcesses) {
            runtimeService.suspendProcessInstanceById(pi.getId());
        }
    }

    @Override
    public void resumeCaseInstance(String caseInstanceId) {
        if (caseInstanceId == null || caseInstanceId.isBlank()) {
            return;
        }
        cmmnRuntimeService.setVariable(caseInstanceId, CASE_SUSPENDED_VAR, Boolean.FALSE);
        List<ProcessInstance> linkedProcesses = runtimeService.createProcessInstanceQuery()
                .suspended()
                .variableValueEquals("parentCaseInstanceId", caseInstanceId)
                .list();
        for (ProcessInstance pi : linkedProcesses) {
            runtimeService.activateProcessInstanceById(pi.getId());
        }
        cmmnRuntimeService.evaluateCriteria(caseInstanceId);
    }

    @Override
    public void terminateCaseInstance(String caseInstanceId) {
        if (caseInstanceId != null && !caseInstanceId.isBlank()) {
            cmmnRuntimeService.terminateCaseInstance(caseInstanceId);
        }
    }

    @Override
    public void suspendProcessInstance(String processInstanceId) {
        if (processInstanceId != null && !processInstanceId.isBlank()) {
            runtimeService.suspendProcessInstanceById(processInstanceId);
        }
    }

    @Override
    public void resumeProcessInstance(String processInstanceId) {
        if (processInstanceId != null && !processInstanceId.isBlank()) {
            runtimeService.activateProcessInstanceById(processInstanceId);
        }
    }

    @Override
    public void terminateProcessInstance(String processInstanceId, String reason) {
        if (processInstanceId != null && !processInstanceId.isBlank()) {
            runtimeService.deleteProcessInstance(processInstanceId, reason != null ? reason : "Terminated by platform");
        }
    }

    @Override
    public void migrateProcessInstance(String processInstanceId, String targetProcessDefinitionId) {
        ProcessInstanceMigrationBuilder builder = processMigrationService
                .createProcessInstanceMigrationBuilder()
                .migrateToProcessDefinition(targetProcessDefinitionId);
        builder.migrate(processInstanceId);
    }

    @Override
    public void claimTask(String taskId, String userId) {
        if (isBpmnTask(taskId)) {
            bpmnTaskService.claim(taskId, userId);
        } else {
            cmmnTaskService.claim(taskId, userId);
        }
    }

    @Override
    public void releaseTask(String taskId) {
        if (isBpmnTask(taskId)) {
            bpmnTaskService.unclaim(taskId);
        } else {
            cmmnTaskService.unclaim(taskId);
        }
    }

    @Override
    public void reassignTask(String taskId, String newAssignee) {
        if (isBpmnTask(taskId)) {
            bpmnTaskService.setAssignee(taskId, newAssignee);
        } else {
            cmmnTaskService.setAssignee(taskId, newAssignee);
        }
    }

    @Override
    public void completeTask(String taskId, Map<String, Object> variables) {
        Map<String, Object> safeVars = variables != null ? variables : Map.of();
        if (isBpmnTask(taskId)) {
            bpmnTaskService.complete(taskId, safeVars);
        } else {
            cmmnTaskService.complete(taskId, safeVars);
        }
    }

    private boolean isBpmnTask(String taskId) {
        return bpmnTaskService.createTaskQuery().taskId(taskId).count() > 0;
    }
}
