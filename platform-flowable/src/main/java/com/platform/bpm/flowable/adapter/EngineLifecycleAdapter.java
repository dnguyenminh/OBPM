package com.platform.bpm.flowable.adapter;

import java.util.Map;

/**
 * Engine-agnostic facade isolating OO-BPM platform services from Flowable internal API changes
 * across major versions (e.g. Flowable 7.x vs 8.x).
 */
public interface EngineLifecycleAdapter {

    String startCaseInstance(String caseDefinitionKey, String businessKey, Map<String, Object> variables);

    String startProcessInstance(String processDefinitionKey, String businessKey, Map<String, Object> variables);

    void evaluateCaseCriteria(String caseInstanceId);

    void deliverBpmnMessage(String businessKey, String messageName);

    void suspendCaseInstance(String caseInstanceId);

    void resumeCaseInstance(String caseInstanceId);

    void terminateCaseInstance(String caseInstanceId);

    void suspendProcessInstance(String processInstanceId);

    void resumeProcessInstance(String processInstanceId);

    void terminateProcessInstance(String processInstanceId, String reason);

    void migrateProcessInstance(String processInstanceId, String targetProcessDefinitionId);

    void claimTask(String taskId, String userId);

    void releaseTask(String taskId);

    void reassignTask(String taskId, String newAssignee);

    void completeTask(String taskId, Map<String, Object> variables);
}
