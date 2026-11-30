package com.platform.bpm.app.web;

import com.platform.bpm.core.audit.AuditModels.AuditContext;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.audit.AuditModels.AuditRecord;
import com.platform.bpm.core.audit.AuditService;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.security.AccessPolicyService;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.flowable.service.ObjectDocumentService;
import com.platform.bpm.flowable.service.ObjectDocumentService.DocumentDownload;
import com.platform.bpm.flowable.service.ObjectDocumentService.DocumentMetadata;
import com.platform.bpm.flowable.service.ObjectMigrationService;
import com.platform.bpm.flowable.service.ObjectMigrationService.BatchMigrationReport;
import com.platform.bpm.flowable.service.ObjectRelationService;
import com.platform.bpm.flowable.service.ObjectRelationService.ChildLink;
import com.platform.bpm.flowable.service.ObjectService;
import com.platform.bpm.flowable.service.ObjectService.CreateObjectCommand;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/objects")
public class ObjectController {

    public record CreateObjectApiRequest(
            String className,
            Integer schemaVersion,
            JsonNode payload,
            String caseDefinitionKey,
            String processDefinitionKey,
            Long slaMinutes,
            Integer baseUrgency
    ) {
    }

    public record PatchObjectApiRequest(
            JsonNode mergePatch,
            Boolean triggerEngine,
            String bpmnMessageName,
            String taskId,
            String reason
    ) {
    }

    public record MigrateObjectApiRequest(
            int targetSchemaVersion,
            JsonNode mergePatch,
            String targetProcessDefinitionId,
            String correlationId
    ) {
    }

    public record BatchMigrateApiRequest(
            String className,
            int fromVersion,
            int toVersion,
            JsonNode mergePatch,
            String targetProcessDefinitionId,
            String correlationId
    ) {
    }

    public record LinkRelationApiRequest(
            UUID childObjectId,
            String relationType,
            String lifecycleMode,
            String subCaseDefinitionKey
    ) {
    }

    private final ObjectService objectService;
    private final ObjectMigrationService migrationService;
    private final ObjectRelationService relationService;
    private final ObjectDocumentService documentService;
    private final AuditService auditService;
    private final AccessPolicyService accessPolicyService;
    private final UserContextExtractor userExtractor;

    public ObjectController(
            ObjectService objectService,
            ObjectMigrationService migrationService,
            ObjectRelationService relationService,
            ObjectDocumentService documentService,
            AuditService auditService,
            AccessPolicyService accessPolicyService,
            UserContextExtractor userExtractor) {
        this.objectService = objectService;
        this.migrationService = migrationService;
        this.relationService = relationService;
        this.documentService = documentService;
        this.auditService = auditService;
        this.accessPolicyService = accessPolicyService;
        this.userExtractor = userExtractor;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ObjInstance createObject(@RequestBody CreateObjectApiRequest req, HttpServletRequest http) throws Exception {
        UserContext user = userExtractor.extract(http);
        AuditContext ctx = new AuditContext(
                user.userId(),
                String.join(",", user.roles()),
                "CREATE",
                null,
                null,
                http.getHeader("X-Correlation-Id")
        );

        Duration sla = (req.slaMinutes() != null && req.slaMinutes() > 0)
                ? Duration.ofMinutes(req.slaMinutes())
                : null;

        return ScopedValue.where(AuditContext.CURRENT, ctx).call(() ->
                objectService.createObject(new CreateObjectCommand(
                        req.className(),
                        req.schemaVersion(),
                        req.payload(),
                        req.caseDefinitionKey(),
                        req.processDefinitionKey(),
                        sla,
                        req.baseUrgency() != null ? req.baseUrgency() : 20,
                        AuditPolicy.DEFAULT
                ))
        );
    }

    @GetMapping("/{id}")
    public ObjInstance getObject(@PathVariable UUID id, HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        ObjInstance obj = objectService.getObject(id);
        accessPolicyService.enforceActionAccess(obj, "READ", user);
        return obj;
    }

    @PatchMapping("/{id}")
    public ObjInstance patchObject(
            @PathVariable UUID id,
            @RequestBody PatchObjectApiRequest req,
            HttpServletRequest http) throws Exception {

        UserContext user = userExtractor.extract(http);
        ObjInstance existing = objectService.getObject(id);
        accessPolicyService.enforceActionAccess(existing, "UPDATE", user);

        AuditContext ctx = new AuditContext(
                user.userId(),
                String.join(",", user.roles()),
                "UPDATE",
                req.taskId(),
                req.reason(),
                http.getHeader("X-Correlation-Id")
        );

        boolean trigger = req.triggerEngine() == null || req.triggerEngine();
        return ScopedValue.where(AuditContext.CURRENT, ctx).call(() ->
                objectService.patchObject(
                        id,
                        root -> applyMergePatch(root, req.mergePatch()),
                        trigger,
                        req.bpmnMessageName(),
                        AuditPolicy.DEFAULT
                )
        );
    }

    @PostMapping("/{id}/suspend")
    public ObjInstance suspend(
            @PathVariable UUID id,
            @RequestParam(required = false) String reason,
            HttpServletRequest http) throws Exception {
        UserContext user = userExtractor.extract(http);
        AuditContext ctx = new AuditContext(user.userId(), String.join(",", user.roles()),
                "CASE_SUSPENDED", null, reason, http.getHeader("X-Correlation-Id"));
        return ScopedValue.where(AuditContext.CURRENT, ctx).call(() -> objectService.suspendCase(id, reason));
    }

    @PostMapping("/{id}/resume")
    public ObjInstance resume(@PathVariable UUID id, HttpServletRequest http) throws Exception {
        UserContext user = userExtractor.extract(http);
        AuditContext ctx = new AuditContext(user.userId(), String.join(",", user.roles()),
                "CASE_RESUMED", null, null, http.getHeader("X-Correlation-Id"));
        return ScopedValue.where(AuditContext.CURRENT, ctx).call(() -> objectService.resumeCase(id));
    }

    @PostMapping("/{id}/terminate")
    public ObjInstance terminate(
            @PathVariable UUID id,
            @RequestParam(required = false) String reason,
            HttpServletRequest http) throws Exception {
        UserContext user = userExtractor.extract(http);
        AuditContext ctx = new AuditContext(user.userId(), String.join(",", user.roles()),
                "CASE_TERMINATED", null, reason, http.getHeader("X-Correlation-Id"));
        return ScopedValue.where(AuditContext.CURRENT, ctx).call(() -> objectService.terminateCase(id, reason));
    }

    @PostMapping("/{id}/migrate")
    public Map<String, Object> migrateSingle(
            @PathVariable UUID id,
            @RequestBody MigrateObjectApiRequest req,
            HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        migrationService.migrateInstance(
                id,
                req.targetSchemaVersion(),
                req.mergePatch() != null ? root -> applyMergePatch(root, req.mergePatch()) : null,
                req.targetProcessDefinitionId(),
                AuditPolicy.DEFAULT,
                user.userId(),
                req.correlationId()
        );
        return Map.of("objectId", id, "targetSchemaVersion", req.targetSchemaVersion(), "status", "MIGRATED");
    }

    @PostMapping("/migrate/batch")
    public BatchMigrationReport migrateBatch(
            @RequestBody BatchMigrateApiRequest req,
            HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        return migrationService.batchMigrateActiveInstances(
                req.className(),
                req.fromVersion(),
                req.toVersion(),
                req.mergePatch() != null ? root -> applyMergePatch(root, req.mergePatch()) : null,
                req.targetProcessDefinitionId(),
                AuditPolicy.DEFAULT,
                user.userId(),
                req.correlationId()
        );
    }

    @GetMapping("/{id}/audit")
    public List<AuditRecord> listAudit(@PathVariable UUID id) {
        return auditService.listHistory(id);
    }

    @PostMapping("/{id}/relations")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> linkRelation(
            @PathVariable UUID id,
            @RequestBody LinkRelationApiRequest req) {
        if (req.subCaseDefinitionKey() != null && !req.subCaseDefinitionKey().isBlank()) {
            String subCaseId = relationService.spawnLinkedSubCase(
                    id, req.childObjectId(), req.subCaseDefinitionKey(), req.relationType());
            return Map.of("parentObjectId", id, "childObjectId", req.childObjectId(), "subCaseInstanceId", subCaseId);
        }
        relationService.linkChild(id, req.childObjectId(), req.relationType(), req.lifecycleMode());
        return Map.of("parentObjectId", id, "childObjectId", req.childObjectId(), "relationType", req.relationType());
    }

    @GetMapping("/{id}/relations")
    public List<ChildLink> listRelations(@PathVariable UUID id) {
        return relationService.listChildren(id);
    }

    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public DocumentMetadata uploadDocument(
            @PathVariable UUID id,
            @RequestParam String docType,
            @RequestParam(required = false) String taskId,
            @RequestParam(defaultValue = "true") boolean triggerOutboxSync,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest http) throws IOException {
        UserContext user = userExtractor.extract(http);
        return documentService.attachDocument(
                id,
                taskId,
                docType,
                file.getOriginalFilename(),
                file.getContentType() != null ? file.getContentType() : MediaType.APPLICATION_OCTET_STREAM_VALUE,
                file.getInputStream(),
                user.userId(),
                triggerOutboxSync
        );
    }

    @GetMapping("/{id}/documents")
    public List<DocumentMetadata> listDocuments(@PathVariable UUID id) {
        return documentService.listByObject(id);
    }

    @GetMapping("/documents/{docId}/download")
    public ResponseEntity<InputStreamResource> downloadDocument(
            @PathVariable UUID docId,
            HttpServletRequest http) {
        UserContext user = userExtractor.extract(http);
        DocumentDownload dl = documentService.downloadDocument(docId, user);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(dl.metadata().contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + dl.metadata().fileName() + "\"")
                .body(new InputStreamResource(dl.content()));
    }

    private ObjectNode applyMergePatch(ObjectNode target, JsonNode patch) {
        if (patch == null || !patch.isObject()) {
            return target;
        }
        for (Map.Entry<String, JsonNode> entry : patch.properties()) {
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val.isNull()) {
                target.remove(key);
            } else if (val.isObject() && target.has(key) && target.get(key).isObject()) {
                applyMergePatch((ObjectNode) target.get(key), val);
            } else {
                target.set(key, val.deepCopy());
            }
        }
        return target;
    }
}
