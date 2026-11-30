package com.platform.bpm.flowable.service;

import com.platform.bpm.core.entity.CaseState;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.sync.ExecutionGuard;
import com.platform.bpm.core.sync.TxObjectCache;
import com.platform.bpm.exposer.outbox.OutboxCoalescingBuffer;
import com.platform.bpm.flowable.adapter.EngineLifecycleAdapter;
import com.platform.bpm.flowable.el.DynamicObjectELResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Manages parent-child object relationships ({@code COMPOSITION} / {@code AGGREGATION}),
 * spawns linked sub-cases with lightweight references only ({@code objectId}, {@code parentObjectId}),
 * batch-loads child payloads via {@link TxObjectCache} (avoiding N+1 queries),
 * and propagates lifecycle transitions guarded by {@link ExecutionGuard}.
 */
@Service
public class ObjectRelationService {

    public record ChildLink(
            UUID childObjectId,
            String className,
            String childCaseInstanceId,
            String relationType,
            String lifecycleMode
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final ObjInstanceRepository objRepo;
    private final EngineLifecycleAdapter lifecycleAdapter;
    private final OutboxCoalescingBuffer outboxBuffer;
    private final TxObjectCache txCache;

    public ObjectRelationService(
            JdbcTemplate jdbcTemplate,
            ObjInstanceRepository objRepo,
            EngineLifecycleAdapter lifecycleAdapter,
            OutboxCoalescingBuffer outboxBuffer,
            TxObjectCache txCache) {
        this.jdbcTemplate = jdbcTemplate;
        this.objRepo = objRepo;
        this.lifecycleAdapter = lifecycleAdapter;
        this.outboxBuffer = outboxBuffer;
        this.txCache = txCache;
    }

    @Transactional
    public void linkChild(
            UUID parentObjectId,
            UUID childObjectId,
            String relationType,
            String lifecycleMode) {
        if (parentObjectId.equals(childObjectId)) {
            throw new IllegalArgumentException("Object cannot be linked to itself: " + parentObjectId);
        }
        String resolvedMode = (lifecycleMode == null || lifecycleMode.isBlank()) ? "LINKED_CASE" : lifecycleMode;
        jdbcTemplate.update("""
                INSERT INTO platform.obj_relation (parent_object_id, child_object_id, relation_type, lifecycle_mode)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (parent_object_id, child_object_id, relation_type) DO NOTHING
                """, parentObjectId, childObjectId, relationType, resolvedMode);
    }

    @Transactional
    public String spawnLinkedSubCase(
            UUID parentObjectId,
            UUID childObjectId,
            String subCaseDefinitionKey,
            String relationType) {
        ObjInstance child = objRepo.findById(childObjectId)
                .orElseThrow(() -> new IllegalArgumentException("Child object not found: " + childObjectId));

        linkChild(parentObjectId, childObjectId, relationType, "LINKED_CASE");

        // Pass ONLY lightweight references into Flowable sub-case (never copy large JSON payloads)
        Map<String, Object> vars = Map.of(
                DynamicObjectELResolver.OBJECT_ID_VAR, childObjectId.toString(),
                "parentObjectId", parentObjectId.toString()
        );

        String subCaseId = ExecutionGuard.callProtected(() ->
                lifecycleAdapter.startCaseInstance(subCaseDefinitionKey, childObjectId.toString(), vars));

        child.setCaseInstanceId(subCaseId);
        child.setCaseState(CaseState.ACTIVE.name());
        child.setUpdatedAt(Instant.now());
        objRepo.save(child);

        outboxBuffer.enqueue(child.getId(), child.getClassName(), subCaseId, "SUBCASE_STARTED");
        return subCaseId;
    }

    @Transactional(readOnly = true)
    public List<ChildLink> listChildren(UUID parentObjectId) {
        return jdbcTemplate.query("""
                SELECT r.child_object_id, o.class_name, o.case_instance_id, r.relation_type, r.lifecycle_mode
                FROM platform.obj_relation r
                JOIN platform.obj_instance o ON o.id = r.child_object_id
                WHERE r.parent_object_id = ?
                ORDER BY r.created_at ASC
                """,
                (rs, rowNum) -> new ChildLink(
                        rs.getObject("child_object_id", UUID.class),
                        rs.getString("class_name"),
                        rs.getString("case_instance_id"),
                        rs.getString("relation_type"),
                        rs.getString("lifecycle_mode")
                ),
                parentObjectId
        );
    }

    @Transactional(readOnly = true)
    public Map<UUID, JsonNode> batchLoadChildPayloads(UUID parentObjectId) {
        List<UUID> childIds = listChildren(parentObjectId).stream()
                .map(ChildLink::childObjectId)
                .toList();

        return txCache.getOrLoadBatch(childIds, missingIds -> {
            Map<UUID, JsonNode> loaded = new LinkedHashMap<>();
            for (ObjInstance obj : objRepo.findAllById(missingIds)) {
                loaded.put(obj.getId(), obj.getPayload());
            }
            return loaded;
        });
    }

    @Transactional
    public void propagateParentTermination(UUID parentObjectId) {
        if (ExecutionGuard.isInsideEngine()) {
            return;
        }
        List<ChildLink> children = findCompositionLinkedChildren(parentObjectId);
        if (children.isEmpty()) {
            return;
        }

        ExecutionGuard.runProtected(() -> {
            for (ChildLink child : children) {
                if (child.childCaseInstanceId() != null && !child.childCaseInstanceId().isBlank()) {
                    lifecycleAdapter.terminateCaseInstance(child.childCaseInstanceId());
                }
                updateChildCaseState(child.childObjectId(), CaseState.TERMINATED.name());
                outboxBuffer.enqueue(child.childObjectId(), child.className(), child.childCaseInstanceId(), "CHILD_TERMINATED");
            }
        });
    }

    @Transactional
    public void propagateParentSuspension(UUID parentObjectId) {
        if (ExecutionGuard.isInsideEngine()) {
            return;
        }
        List<ChildLink> children = findCompositionLinkedChildren(parentObjectId);
        if (children.isEmpty()) {
            return;
        }

        ExecutionGuard.runProtected(() -> {
            for (ChildLink child : children) {
                if (child.childCaseInstanceId() != null && !child.childCaseInstanceId().isBlank()) {
                    lifecycleAdapter.suspendCaseInstance(child.childCaseInstanceId());
                }
                updateChildCaseState(child.childObjectId(), CaseState.SUSPENDED.name());
                outboxBuffer.enqueue(child.childObjectId(), child.className(), child.childCaseInstanceId(), "CHILD_SUSPENDED");
            }
        });
    }

    @Transactional
    public void propagateParentResume(UUID parentObjectId) {
        if (ExecutionGuard.isInsideEngine()) {
            return;
        }
        List<ChildLink> children = findCompositionLinkedChildren(parentObjectId);
        if (children.isEmpty()) {
            return;
        }

        ExecutionGuard.runProtected(() -> {
            for (ChildLink child : children) {
                if (child.childCaseInstanceId() != null && !child.childCaseInstanceId().isBlank()) {
                    lifecycleAdapter.resumeCaseInstance(child.childCaseInstanceId());
                }
                updateChildCaseState(child.childObjectId(), CaseState.ACTIVE.name());
                outboxBuffer.enqueue(child.childObjectId(), child.className(), child.childCaseInstanceId(), "CHILD_RESUMED");
            }
        });
    }

    private List<ChildLink> findCompositionLinkedChildren(UUID parentObjectId) {
        return jdbcTemplate.query("""
                SELECT r.child_object_id, o.class_name, o.case_instance_id, r.relation_type, r.lifecycle_mode
                FROM platform.obj_relation r
                JOIN platform.obj_instance o ON o.id = r.child_object_id
                WHERE r.parent_object_id = ?
                  AND r.relation_type = 'COMPOSITION'
                  AND r.lifecycle_mode = 'LINKED_CASE'
                """,
                (rs, rowNum) -> new ChildLink(
                        rs.getObject("child_object_id", UUID.class),
                        rs.getString("class_name"),
                        rs.getString("case_instance_id"),
                        rs.getString("relation_type"),
                        rs.getString("lifecycle_mode")
                ),
                parentObjectId
        );
    }

    private void updateChildCaseState(UUID childObjectId, String state) {
        jdbcTemplate.update("""
                UPDATE platform.obj_instance
                SET case_state = ?, updated_at = NOW()
                WHERE id = ?
                """, state, childObjectId);
    }
}
