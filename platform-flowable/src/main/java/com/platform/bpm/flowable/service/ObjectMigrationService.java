package com.platform.bpm.flowable.service;

import com.platform.bpm.core.audit.AuditModels.AuditContext;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.audit.AuditService;
import com.platform.bpm.core.entity.CaseState;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.schema.SchemaValidatorService;
import com.platform.bpm.core.sync.TxObjectCache;
import com.platform.bpm.exposer.outbox.OutboxCoalescingBuffer;
import com.platform.bpm.flowable.adapter.EngineLifecycleAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Migrates running business object instances (single or controlled batch) to a newer
 * {@code schema_version}, validating transformed payloads, recording {@code MIGRATE} audit logs,
 * optionally migrating Flowable process definitions, and scheduling Read Model re-projection.
 */
@Service
public class ObjectMigrationService {

    private static final Logger log = LoggerFactory.getLogger(ObjectMigrationService.class);

    public record BatchMigrationReport(
            String className,
            int fromVersion,
            int toVersion,
            int totalCandidates,
            List<UUID> migratedIds,
            Map<UUID, String> failures
    ) {
    }

    private final ObjInstanceRepository objRepo;
    private final SchemaValidatorService schemaValidator;
    private final AuditService auditService;
    private final OutboxCoalescingBuffer outboxBuffer;
    private final EngineLifecycleAdapter lifecycleAdapter;
    private final TxObjectCache txCache;
    private final ObjectMapper objectMapper;

    public ObjectMigrationService(
            ObjInstanceRepository objRepo,
            SchemaValidatorService schemaValidator,
            AuditService auditService,
            OutboxCoalescingBuffer outboxBuffer,
            EngineLifecycleAdapter lifecycleAdapter,
            TxObjectCache txCache,
            ObjectMapper objectMapper) {
        this.objRepo = objRepo;
        this.schemaValidator = schemaValidator;
        this.auditService = auditService;
        this.outboxBuffer = outboxBuffer;
        this.lifecycleAdapter = lifecycleAdapter;
        this.txCache = txCache;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void migrateInstance(
            UUID objectId,
            int targetSchemaVersion,
            UnaryOperator<ObjectNode> payloadTransformer,
            String targetProcessDefinitionId,
            AuditPolicy auditPolicy,
            String actorId,
            String correlationId) {

        ObjInstance entity = objRepo.findById(objectId)
                .orElseThrow(() -> new IllegalArgumentException("Object not found: " + objectId));

        JsonNode oldPayload = entity.getPayload().deepCopy();
        ObjectNode workingCopy = entity.getPayload().isObject()
                ? (ObjectNode) entity.getPayload().deepCopy()
                : objectMapper.createObjectNode();

        ObjectNode transformed = payloadTransformer != null
                ? payloadTransformer.apply(workingCopy)
                : workingCopy;

        schemaValidator.validate(entity.getClassName(), targetSchemaVersion, transformed);

        entity.setPayload(transformed);
        entity.setSchemaVersion(targetSchemaVersion);
        entity.setUpdatedAt(Instant.now());
        objRepo.save(entity);
        txCache.putPayload(entity.getId(), transformed);

        AuditContext migrateCtx = new AuditContext(
                actorId != null ? actorId : "SYSTEM",
                "SYSTEM_MIGRATION",
                "MIGRATE",
                null,
                "Schema migration to v" + targetSchemaVersion,
                correlationId
        );

        ScopedValue.where(AuditContext.CURRENT, migrateCtx).run(() ->
                auditService.recordDiff(entity, oldPayload, transformed, auditPolicy)
        );

        if (targetProcessDefinitionId != null && !targetProcessDefinitionId.isBlank()) {
            String processId = entity.getProcessInstanceId() != null
                    ? entity.getProcessInstanceId()
                    : entity.getCaseInstanceId();
            if (processId != null && !processId.isBlank()) {
                lifecycleAdapter.migrateProcessInstance(processId, targetProcessDefinitionId);
            }
        }

        outboxBuffer.enqueue(entity.getId(), entity.getClassName(), entity.getCaseInstanceId(), "OBJECT_MIGRATED");
    }

    public BatchMigrationReport batchMigrateActiveInstances(
            String className,
            int fromVersion,
            int toVersion,
            UnaryOperator<ObjectNode> payloadTransformer,
            String targetProcessDefinitionId,
            AuditPolicy auditPolicy,
            String actorId,
            String correlationId) {

        List<ObjInstance> candidates = objRepo.findByClassNameAndSchemaVersionAndCaseState(
                className, fromVersion, CaseState.ACTIVE.name());

        List<UUID> migrated = new ArrayList<>();
        Map<UUID, String> failures = new LinkedHashMap<>();

        for (ObjInstance candidate : candidates) {
            try {
                migrateInstance(
                        candidate.getId(),
                        toVersion,
                        payloadTransformer,
                        targetProcessDefinitionId,
                        auditPolicy,
                        actorId,
                        correlationId
                );
                migrated.add(candidate.getId());
            } catch (Exception ex) {
                log.warn("Batch migration failed for objectId={}: {}", candidate.getId(), ex.getMessage());
                failures.put(candidate.getId(), ex.getMessage());
            }
        }

        return new BatchMigrationReport(
                className,
                fromVersion,
                toVersion,
                candidates.size(),
                List.copyOf(migrated),
                Map.copyOf(failures)
        );
    }
}
