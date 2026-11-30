package com.platform.bpm.flowable.service;

import com.platform.bpm.core.audit.AuditModels.AuditContext;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.audit.AuditService;
import com.platform.bpm.core.dispatch.OutboundDispatchService;
import com.platform.bpm.core.entity.CaseState;
import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ClassDefRepository;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.schema.SchemaValidatorService;
import com.platform.bpm.core.sla.SlaService;
import com.platform.bpm.core.sync.ExecutionGuard;
import com.platform.bpm.core.sync.TxObjectCache;
import com.platform.bpm.exposer.outbox.OutboxCoalescingBuffer;
import com.platform.bpm.flowable.adapter.EngineLifecycleAdapter;
import com.platform.bpm.flowable.el.DynamicObjectELResolver;
import com.platform.bpm.flowable.el.SafeObjectView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Central OO-BPM Write Model service managing Business Object CRUD, Transaction-Scoped Cache,
 * JSON Schema validation, Delta Audit Trail, Outbox & Webhook emission, SLA synchronization,
 * and re-entrancy-guarded Flowable 8 Case/Process lifecycle orchestration.
 */
@Service
public class ObjectService {

    public record CreateObjectCommand(
            String className,
            Integer schemaVersion,
            JsonNode payload,
            String caseDefinitionKey,
            String processDefinitionKey,
            Duration slaDuration,
            int baseUrgency,
            AuditPolicy auditPolicy
    ) {
    }

    private final ObjInstanceRepository objRepo;
    private final ClassDefRepository classDefRepo;
    private final SchemaValidatorService schemaValidator;
    private final TxObjectCache txCache;
    private final AuditService auditService;
    private final OutboxCoalescingBuffer outboxBuffer;
    private final OutboundDispatchService outboundDispatchService;
    private final SlaService slaService;
    private final EngineLifecycleAdapter lifecycleAdapter;
    private final ObjectRelationService relationService;
    private final ObjectMapper objectMapper;

    public ObjectService(
            ObjInstanceRepository objRepo,
            ClassDefRepository classDefRepo,
            SchemaValidatorService schemaValidator,
            TxObjectCache txCache,
            AuditService auditService,
            OutboxCoalescingBuffer outboxBuffer,
            OutboundDispatchService outboundDispatchService,
            SlaService slaService,
            EngineLifecycleAdapter lifecycleAdapter,
            ObjectRelationService relationService,
            ObjectMapper objectMapper) {
        this.objRepo = objRepo;
        this.classDefRepo = classDefRepo;
        this.schemaValidator = schemaValidator;
        this.txCache = txCache;
        this.auditService = auditService;
        this.outboxBuffer = outboxBuffer;
        this.outboundDispatchService = outboundDispatchService;
        this.slaService = slaService;
        this.lifecycleAdapter = lifecycleAdapter;
        this.relationService = relationService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public ObjInstance createObject(CreateObjectCommand cmd) {
        int resolvedVersion = resolveSchemaVersion(cmd.className(), cmd.schemaVersion());
        schemaValidator.validate(cmd.className(), resolvedVersion, cmd.payload());

        UUID id = UUID.randomUUID();
        Instant now = Instant.now();

        ObjInstance entity = new ObjInstance();
        entity.setId(id);
        entity.setClassName(cmd.className());
        entity.setSchemaVersion(resolvedVersion);
        entity.setCaseState(CaseState.ACTIVE.name());
        entity.setPayload(cmd.payload().deepCopy());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        objRepo.saveAndFlush(entity);
        txCache.putPayload(id, entity.getPayload());

        // Start Flowable Case and/or Process passing ONLY lightweight objectId reference (never full JSON)
        Map<String, Object> lightweightVars = Map.of(DynamicObjectELResolver.OBJECT_ID_VAR, id.toString());
        ExecutionGuard.runProtected(() -> {
            if (cmd.caseDefinitionKey() != null && !cmd.caseDefinitionKey().isBlank()) {
                String caseId = lifecycleAdapter.startCaseInstance(
                        cmd.caseDefinitionKey(), id.toString(), lightweightVars);
                entity.setCaseInstanceId(caseId);
            }
            if (cmd.processDefinitionKey() != null && !cmd.processDefinitionKey().isBlank()) {
                String processId = lifecycleAdapter.startProcessInstance(
                        cmd.processDefinitionKey(), id.toString(), lightweightVars);
                entity.setProcessInstanceId(processId);
            }
        });

        if (entity.getCaseInstanceId() != null || entity.getProcessInstanceId() != null) {
            objRepo.save(entity);
        }

        if (cmd.slaDuration() != null && !cmd.slaDuration().isZero() && !cmd.slaDuration().isNegative()) {
            int urgency = cmd.baseUrgency() > 0 ? cmd.baseUrgency() : 20;
            slaService.startSla(id, cmd.className(), "DEFAULT_CASE_SLA", cmd.slaDuration(), urgency);
        }

        AuditContext ctx = AuditContext.CURRENT.isBound()
                ? AuditContext.CURRENT.get()
                : new AuditContext("SYSTEM", "SYSTEM", "CREATE", null, null, null);
        ScopedValue.where(AuditContext.CURRENT, ctx).run(() ->
                auditService.recordDiff(entity, null, entity.getPayload(), cmd.auditPolicy())
        );

        outboxBuffer.enqueue(id, entity.getClassName(), entity.getCaseInstanceId(), "OBJECT_CREATED");
        outboundDispatchService.enqueueWebhooksForEvent(
                entity.getClassName(), "OBJECT_CREATED", id, entity.getPayload());

        return entity;
    }

    @Transactional(readOnly = true)
    public ObjInstance getObject(UUID objectId) {
        return objRepo.findById(objectId)
                .orElseThrow(() -> new IllegalArgumentException("Object not found: " + objectId));
    }

    @Transactional(readOnly = true)
    public JsonNode loadPayload(String rawObjectId) {
        if (rawObjectId == null || rawObjectId.isBlank()) {
            return null;
        }
        return loadPayload(UUID.fromString(rawObjectId));
    }

    @Transactional(readOnly = true)
    public JsonNode loadPayload(UUID objectId) {
        return txCache.getOrLoad(objectId, id -> objRepo.findById(id)
                .map(ObjInstance::getPayload)
                .orElse(null));
    }

    @Transactional(readOnly = true)
    public Object loadProjection(String rawObjectId) {
        JsonNode payload = loadPayload(rawObjectId);
        return SafeObjectView.wrap(payload);
    }

    @Transactional
    public ObjInstance patchObject(
            UUID objectId,
            UnaryOperator<ObjectNode> patcher,
            boolean triggerEngine,
            String bpmnMessageName,
            AuditPolicy auditPolicy) {

        ObjInstance entity = objRepo.findById(objectId)
                .orElseThrow(() -> new IllegalArgumentException("Object not found: " + objectId));

        JsonNode oldPayload = entity.getPayload().deepCopy();
        ObjectNode workingCopy = entity.getPayload().isObject()
                ? (ObjectNode) entity.getPayload().deepCopy()
                : objectMapper.createObjectNode();

        ObjectNode updated = patcher != null ? patcher.apply(workingCopy) : workingCopy;
        schemaValidator.validate(entity.getClassName(), entity.getSchemaVersion(), updated);

        entity.setPayload(updated);
        entity.setUpdatedAt(Instant.now());
        objRepo.saveAndFlush(entity);
        txCache.putPayload(objectId, updated);

        auditService.recordDiff(entity, oldPayload, updated, auditPolicy);

        outboxBuffer.enqueue(entity.getId(), entity.getClassName(), entity.getCaseInstanceId(), "OBJECT_UPDATED");
        outboundDispatchService.enqueueWebhooksForEvent(
                entity.getClassName(), "OBJECT_UPDATED", entity.getId(), updated);

        if (triggerEngine && !ExecutionGuard.isInsideEngine()) {
            ExecutionGuard.runProtected(() -> {
                if (entity.getCaseInstanceId() != null && !entity.getCaseInstanceId().isBlank()) {
                    lifecycleAdapter.evaluateCaseCriteria(entity.getCaseInstanceId());
                }
                if (bpmnMessageName != null && !bpmnMessageName.isBlank()) {
                    lifecycleAdapter.deliverBpmnMessage(entity.getId().toString(), bpmnMessageName);
                }
            });
        }

        return entity;
    }

    @Transactional
    public ObjInstance suspendCase(UUID objectId, String reason) {
        ObjInstance entity = getObject(objectId);
        entity.setCaseState(CaseState.SUSPENDED.name());
        entity.setUpdatedAt(Instant.now());
        objRepo.save(entity);

        slaService.pauseActiveSlas(objectId);

        if (!ExecutionGuard.isInsideEngine()) {
            ExecutionGuard.runProtected(() -> {
                if (entity.getCaseInstanceId() != null) {
                    lifecycleAdapter.suspendCaseInstance(entity.getCaseInstanceId());
                }
                if (entity.getProcessInstanceId() != null) {
                    lifecycleAdapter.suspendProcessInstance(entity.getProcessInstanceId());
                }
            });
            relationService.propagateParentSuspension(objectId);
        }

        auditService.recordAction(entity, "CASE_SUSPENDED", Map.of("reason", reason != null ? reason : ""));
        outboxBuffer.enqueue(objectId, entity.getClassName(), entity.getCaseInstanceId(), "CASE_SUSPENDED");
        return entity;
    }

    @Transactional
    public ObjInstance resumeCase(UUID objectId) {
        ObjInstance entity = getObject(objectId);
        entity.setCaseState(CaseState.ACTIVE.name());
        entity.setUpdatedAt(Instant.now());
        objRepo.save(entity);

        slaService.resumePausedSlas(objectId);

        if (!ExecutionGuard.isInsideEngine()) {
            ExecutionGuard.runProtected(() -> {
                if (entity.getCaseInstanceId() != null) {
                    lifecycleAdapter.resumeCaseInstance(entity.getCaseInstanceId());
                }
                if (entity.getProcessInstanceId() != null) {
                    lifecycleAdapter.resumeProcessInstance(entity.getProcessInstanceId());
                }
            });
            relationService.propagateParentResume(objectId);
        }

        auditService.recordAction(entity, "CASE_RESUMED", Map.of());
        outboxBuffer.enqueue(objectId, entity.getClassName(), entity.getCaseInstanceId(), "CASE_RESUMED");
        return entity;
    }

    @Transactional
    public ObjInstance terminateCase(UUID objectId, String reason) {
        ObjInstance entity = getObject(objectId);
        entity.setCaseState(CaseState.TERMINATED.name());
        entity.setUpdatedAt(Instant.now());
        objRepo.save(entity);

        slaService.cancelActiveSlas(objectId);

        if (!ExecutionGuard.isInsideEngine()) {
            ExecutionGuard.runProtected(() -> {
                if (entity.getCaseInstanceId() != null) {
                    lifecycleAdapter.terminateCaseInstance(entity.getCaseInstanceId());
                }
                if (entity.getProcessInstanceId() != null) {
                    lifecycleAdapter.terminateProcessInstance(entity.getProcessInstanceId(), reason);
                }
            });
            relationService.propagateParentTermination(objectId);
        }

        auditService.recordAction(entity, "CASE_TERMINATED", Map.of("reason", reason != null ? reason : ""));
        outboxBuffer.enqueue(objectId, entity.getClassName(), entity.getCaseInstanceId(), "CASE_TERMINATED");
        outboundDispatchService.enqueueWebhooksForEvent(
                entity.getClassName(), "CASE_TERMINATED", objectId, entity.getPayload());
        return entity;
    }

    private int resolveSchemaVersion(String className, Integer requestedVersion) {
        if (requestedVersion != null && requestedVersion > 0) {
            return requestedVersion;
        }
        return classDefRepo.findTopByClassNameAndStatusOrderByVersionDesc(className, ClassDefStatus.PUBLISHED)
                .map(ClassDef::getVersion)
                .orElseThrow(() -> new IllegalArgumentException("No PUBLISHED ClassDef found for: " + className));
    }
}
