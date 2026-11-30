package com.platform.bpm.flowable.service;

import com.platform.bpm.core.audit.AuditModels.AuditContext;
import com.platform.bpm.core.audit.AuditService;
import com.platform.bpm.core.document.DocumentStoragePort;
import com.platform.bpm.core.document.DocumentStoragePort.StoredObject;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.security.AccessPolicyService;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.exposer.outbox.OutboxCoalescingBuffer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Manages versioned Document/Attachment metadata in {@code platform.obj_document}
 * while keeping binary content in external Object Storage ({@link DocumentStoragePort})
 * and enforcing object-level authorization (anti-IDOR) on download.
 */
@Service
public class ObjectDocumentService {

    public record DocumentMetadata(
            UUID id,
            UUID objectId,
            String caseInstanceId,
            String taskId,
            String docType,
            String fileName,
            String contentType,
            long fileSize,
            String sha256Hex,
            String storageBucket,
            String storageKey,
            int version,
            boolean latest,
            String uploadedBy,
            Instant createdAt
    ) {
    }

    public record DocumentDownload(
            DocumentMetadata metadata,
            InputStream content
    ) {
    }

    private final ObjInstanceRepository objRepo;
    private final DocumentStoragePort storagePort;
    private final JdbcTemplate jdbcTemplate;
    private final OutboxCoalescingBuffer outboxBuffer;
    private final AuditService auditService;
    private final AccessPolicyService accessPolicyService;

    public ObjectDocumentService(
            ObjInstanceRepository objRepo,
            DocumentStoragePort storagePort,
            JdbcTemplate jdbcTemplate,
            OutboxCoalescingBuffer outboxBuffer,
            AuditService auditService,
            AccessPolicyService accessPolicyService) {
        this.objRepo = objRepo;
        this.storagePort = storagePort;
        this.jdbcTemplate = jdbcTemplate;
        this.outboxBuffer = outboxBuffer;
        this.auditService = auditService;
        this.accessPolicyService = accessPolicyService;
    }

    @Transactional
    public DocumentMetadata attachDocument(
            UUID objectId,
            String taskId,
            String docType,
            String fileName,
            String contentType,
            InputStream content,
            String actorId,
            boolean triggerOutboxSync) {

        ObjInstance obj = objRepo.findById(objectId)
                .orElseThrow(() -> new IllegalArgumentException("Object not found: " + objectId));

        StoredObject stored = storagePort.store(objectId.toString(), docType, fileName, contentType, content);

        Integer currentMaxVersion = jdbcTemplate.queryForObject("""
                SELECT COALESCE(MAX(version), 0)
                FROM platform.obj_document
                WHERE object_id = ? AND doc_type = ?
                """, Integer.class, objectId, docType);

        int nextVersion = (currentMaxVersion != null ? currentMaxVersion : 0) + 1;

        jdbcTemplate.update("""
                UPDATE platform.obj_document
                SET is_latest = FALSE
                WHERE object_id = ? AND doc_type = ? AND is_latest = TRUE
                """, objectId, docType);

        UUID docId = UUID.randomUUID();
        Instant now = Instant.now();
        String resolvedActor = AuditContext.CURRENT.isBound()
                ? AuditContext.CURRENT.get().actorId()
                : (actorId != null ? actorId : "SYSTEM");

        jdbcTemplate.update("""
                INSERT INTO platform.obj_document (
                    id, object_id, case_instance_id, task_id, doc_type,
                    file_name, content_type, file_size, sha256_hex,
                    storage_bucket, storage_key, version, is_latest, uploaded_by, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?)
                """,
                docId,
                objectId,
                obj.getCaseInstanceId(),
                taskId,
                docType,
                fileName,
                contentType,
                stored.size(),
                stored.sha256Hex(),
                stored.bucket(),
                stored.objectKey(),
                nextVersion,
                resolvedActor,
                Timestamp.from(now)
        );

        AuditContext docCtx = AuditContext.CURRENT.isBound()
                ? AuditContext.CURRENT.get()
                : new AuditContext(resolvedActor, "USER", "DOCUMENT_ATTACHED", taskId, null, null);

        ScopedValue.where(AuditContext.CURRENT, docCtx).run(() ->
                auditService.recordAction(obj, "DOCUMENT_ATTACHED", Map.of(
                        "documentId", docId.toString(),
                        "docType", docType,
                        "fileName", fileName,
                        "version", nextVersion,
                        "sha256", stored.sha256Hex()
                ))
        );

        if (triggerOutboxSync) {
            outboxBuffer.enqueue(obj.getId(), obj.getClassName(), obj.getCaseInstanceId(), "DOCUMENT_ATTACHED");
        }

        return new DocumentMetadata(
                docId,
                objectId,
                obj.getCaseInstanceId(),
                taskId,
                docType,
                fileName,
                contentType,
                stored.size(),
                stored.sha256Hex(),
                stored.bucket(),
                stored.objectKey(),
                nextVersion,
                true,
                resolvedActor,
                now
        );
    }

    @Transactional(readOnly = true)
    public List<DocumentMetadata> listByObject(UUID objectId) {
        return jdbcTemplate.query("""
                SELECT id, object_id, case_instance_id, task_id, doc_type,
                       file_name, content_type, file_size, sha256_hex,
                       storage_bucket, storage_key, version, is_latest, uploaded_by, created_at
                FROM platform.obj_document
                WHERE object_id = ?
                ORDER BY created_at DESC, version DESC
                """, this::mapRow, objectId);
    }

    @Transactional(readOnly = true)
    public DocumentDownload downloadDocument(UUID documentId, UserContext user) {
        List<DocumentMetadata> rows = jdbcTemplate.query("""
                SELECT id, object_id, case_instance_id, task_id, doc_type,
                       file_name, content_type, file_size, sha256_hex,
                       storage_bucket, storage_key, version, is_latest, uploaded_by, created_at
                FROM platform.obj_document
                WHERE id = ?
                """, this::mapRow, documentId);

        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Document not found: " + documentId);
        }

        DocumentMetadata meta = rows.getFirst();
        ObjInstance obj = objRepo.findById(meta.objectId())
                .orElseThrow(() -> new IllegalArgumentException("Parent object not found: " + meta.objectId()));

        // Enforce object-level PEP authorization before streaming binary content (anti-IDOR)
        accessPolicyService.enforceActionAccess(obj, "READ", user);

        InputStream stream = storagePort.load(meta.storageBucket(), meta.storageKey());
        return new DocumentDownload(meta, stream);
    }

    private DocumentMetadata mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DocumentMetadata(
                rs.getObject("id", UUID.class),
                rs.getObject("object_id", UUID.class),
                rs.getString("case_instance_id"),
                rs.getString("task_id"),
                rs.getString("doc_type"),
                rs.getString("file_name"),
                rs.getString("content_type"),
                rs.getLong("file_size"),
                rs.getString("sha256_hex"),
                rs.getString("storage_bucket"),
                rs.getString("storage_key"),
                rs.getInt("version"),
                rs.getBoolean("is_latest"),
                rs.getString("uploaded_by"),
                rs.getTimestamp("created_at").toInstant()
        );
    }
}
