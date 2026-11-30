package com.platform.bpm.app.flowable;

import com.platform.bpm.core.audit.AuditModels.AuditMode;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.security.ConditionNode;
import com.platform.bpm.core.security.ConditionNode.Compare;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.exposer.outbox.OutboxExposerWorker;
import com.platform.bpm.exposer.query.AdvancedWorklistService;
import com.platform.bpm.exposer.query.SavedFilterModels.SaveFilterRequest;
import com.platform.bpm.exposer.query.SavedFilterService;
import com.platform.bpm.exposer.query.WorklistQueryService.PolicyBinding;
import com.platform.bpm.flowable.service.ObjectDocumentService;
import com.platform.bpm.flowable.service.ObjectMigrationService;
import com.platform.bpm.flowable.service.ObjectRelationService;
import com.platform.bpm.flowable.service.ObjectService;
import com.platform.bpm.flowable.service.ObjectService.CreateObjectCommand;
import org.flowable.cmmn.api.CmmnTaskService;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.data.redis.repositories.enabled=false",
        // The background workers must not run here: they would claim the outbox events before the
        // test drives them manually and would race with the TRUNCATE in setUp() (foreign key
        // violations on platform.idx_loanorder).
        "platform.exposer.worker-enabled=false",
        "platform.dispatch.worker-enabled=false",
        // Neither process definition contains an asynchronous job, so the Flowable job executor is
        // pure overhead here. Without this it keeps polling the database after Testcontainers has
        // stopped the container and the JVM shutdown blocks for minutes.
        "flowable.async-executor-activate=false",
        // ... and the pool must not wait 30s for a connection that can no longer be established.
        "spring.datasource.hikari.connection-timeout=2000"
})
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
class ObjectMigrationIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("bpm_platform_test")
            .withUsername("bpm_user")
            .withPassword("bpm_password");

    @Autowired
    private ObjectMigrationService migrationService;

    @Autowired
    private ObjectService objectService;

    @Autowired
    private ObjectRelationService relationService;

    @Autowired
    private ObjectDocumentService documentService;

    @Autowired
    private OutboxExposerWorker exposerWorker;

    @Autowired
    private SavedFilterService savedFilterService;

    @Autowired
    private AdvancedWorklistService worklistService;

    @Autowired
    private TaskService bpmnTaskService;

    @Autowired
    private CmmnTaskService cmmnTaskService;

    @Autowired
    private ObjInstanceRepository objRepo;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper mapper;

    private UUID objectId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE platform.idx_loanorder, platform.outbox_event, platform.obj_document, platform.obj_relation, platform.sla_instance, platform.obj_instance CASCADE");
        jdbcTemplate.execute("TRUNCATE TABLE platform.audit_log, platform.worklist_saved_filter");

        // Ensure class_def v2 exists for LoanOrder (inheriting WorkObject v1)
        jdbcTemplate.update("""
                INSERT INTO platform.class_def (id, class_name, version, parent_class, json_schema, expose_mapping, status)
                SELECT gen_random_uuid(), 'LoanOrder', 2, 'WorkObject', json_schema, expose_mapping, 'PUBLISHED'
                FROM platform.class_def
                WHERE class_name = 'LoanOrder' AND version = 1
                ON CONFLICT (class_name, version) DO NOTHING
                """);

        objectId = UUID.randomUUID();
        JsonNode initialPayload = mapper.readTree("""
                {
                  "customer": {
                    "name": "Le Minh C",
                    "nationalId": "079090555666"
                  },
                  "loan": {
                    "amount": 350000000,
                    "status": "DRAFT",
                    "branchCode": "HCM_01"
                  }
                }
                """);

        ObjInstance obj = new ObjInstance();
        obj.setId(objectId);
        obj.setClassName("LoanOrder");
        obj.setSchemaVersion(1);
        obj.setCaseInstanceId("case-mig-001");
        obj.setPayload(initialPayload);
        obj.setUpdatedAt(Instant.now());
        objRepo.save(obj);
    }

    @Test
    @DisplayName("Migrate instance to schema v2 updates payload, records AuditLog (MIGRATE), and enqueues Outbox")
    void shouldMigrateObjectSchemaVersionAndRecordAuditAndOutbox() {
        AuditPolicy policy = new AuditPolicy(
                Map.of("$.customer.nationalId", AuditMode.MASKED),
                Map.of()
        );

        migrationService.migrateInstance(
                objectId,
                2,
                (ObjectNode root) -> {
                    ObjectNode loan = (ObjectNode) root.get("loan");
                    loan.put("status", "SUBMITTED");
                    loan.put("approvalNote", "Upgraded schema v1 -> v2");
                    return root;
                },
                null,
                policy,
                "mig-operator-01",
                "corr-mig-001"
        );

        ObjInstance updated = objRepo.findById(objectId).orElseThrow();
        assertThat(updated.getSchemaVersion()).isEqualTo(2);
        assertThat(updated.getPayload().at("/loan/status").asString()).isEqualTo("SUBMITTED");
        assertThat(updated.getPayload().at("/loan/approvalNote").asString()).isEqualTo("Upgraded schema v1 -> v2");

        List<Map<String, Object>> auditRows = jdbcTemplate.queryForList(
                "SELECT action_type, actor_id, schema_version, correlation_id FROM platform.audit_log WHERE object_id = ?",
                objectId
        );
        assertThat(auditRows).hasSize(1);
        assertThat(auditRows.getFirst().get("action_type")).isEqualTo("MIGRATE");
        assertThat(auditRows.getFirst().get("actor_id")).isEqualTo("mig-operator-01");
        assertThat(auditRows.getFirst().get("schema_version")).isEqualTo(2);
        assertThat(auditRows.getFirst().get("correlation_id")).isEqualTo("corr-mig-001");

        Long outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM platform.outbox_event WHERE object_id = ? AND status = 'PENDING'",
                Long.class,
                objectId
        );
        assertThat(outboxCount).isEqualTo(1L);
    }

    @Test
    @DisplayName("Full OO-BPM E2E: Flowable 8 DynamicObjectELResolver + Outbox Exposer + Document Versioning + Get Next Work")
    void shouldExecuteFullOoBpmFlowEndToEnd() {
        JsonNode highValueLoan = mapper.readTree("""
                {
                  "customer": { "name": "Tran Thi B", "nationalId": "079091112223" },
                  "loan": { "amount": 800000000, "status": "SUBMITTED", "branchCode": "HCM_01" }
                }
                """);

        // 1. Create Business Object and launch BPMN process (gateway evaluates ${obj.loan.amount > 500000000})
        ObjInstance created = objectService.createObject(new CreateObjectCommand(
                "LoanOrder",
                1,
                highValueLoan,
                null,
                "loanApprovalProcess",
                Duration.ofHours(4),
                50,
                AuditPolicy.DEFAULT
        ));

        // Verify Flowable 8 routed to seniorApprovalTask using DynamicObjectELResolver
        List<Task> tasks = bpmnTaskService.createTaskQuery()
                .processInstanceBusinessKey(created.getId().toString())
                .list();
        assertThat(tasks).hasSize(1);
        assertThat(tasks.getFirst().getTaskDefinitionKey()).isEqualTo("seniorApprovalTask");

        // 2. Attach versioned documents
        var docV1 = documentService.attachDocument(
                created.getId(), tasks.getFirst().getId(), "INCOME_PROOF", "payslip_v1.pdf",
                "application/pdf", new ByteArrayInputStream("v1".getBytes(StandardCharsets.UTF_8)), "officer-1", false
        );
        var docV2 = documentService.attachDocument(
                created.getId(), tasks.getFirst().getId(), "INCOME_PROOF", "payslip_v2.pdf",
                "application/pdf", new ByteArrayInputStream("v2".getBytes(StandardCharsets.UTF_8)), "officer-1", true
        );
        assertThat(docV1.version()).isEqualTo(1);
        assertThat(docV2.version()).isEqualTo(2);
        assertThat(documentService.listByObject(created.getId())).hasSize(2);

        // 3. Run CQRS Outbox Exposer to project into platform.idx_loanorder
        int exposed = exposerWorker.processBatchOnce(50);
        assertThat(exposed).isGreaterThanOrEqualTo(1);

        // 4. Query Advanced Worklist with Saved Filter + atomic Get Next Work
        UserContext seniorApprover = new UserContext(
                "senior-01",
                Set.of("SENIOR_APPROVER"),
                Map.of("approvalLimit", 1_000_000_000L)
        );
        List<PolicyBinding> policies = List.of(
                new PolicyBinding("SENIOR_APPROVER", Compare.lteUserAttr("loan_amount", "approvalLimit"))
        );

        var savedFilter = savedFilterService.upsertFilter(
                new SaveFilterRequest(
                        "LoanOrder",
                        "HCM High Value",
                        "SENIOR_APPROVER",
                        Compare.eq("branch_code", "HCM_01"),
                        "urgency_score",
                        "DESC"
                ),
                seniorApprover
        );

        List<Map<String, Object>> worklist = worklistService.queryWorklist(
                "idx_loanorder", seniorApprover, policies, savedFilter,
                Set.of("loan_amount", "branch_code", "loan_status"), 20, 0
        );
        assertThat(worklist).hasSize(1);
        // PostgreSQL TEXT[] columns must be mapped to plain lists: the driver's array object
        // otherwise exposes the whole PGConnection graph and breaks JSON serialization.
        assertThat(worklist.getFirst().get("active_candidate_groups")).isInstanceOf(List.class);
        assertThat(worklist.getFirst().get("active_candidate_groups")).isEqualTo(List.of("SENIOR_APPROVER"));

        var claimed = worklistService.claimNextWork(
                "idx_loanorder", seniorApprover, policies, savedFilter,
                Set.of("loan_amount", "branch_code", "loan_status")
        );
        assertThat(claimed.claimed()).isTrue();
        assertThat(claimed.objectId()).isEqualTo(created.getId());

        // 5. Link a child object and verify batch payload loading
        relationService.linkChild(created.getId(), objectId, "COMPOSITION", "EMBEDDED_ONLY");
        Map<UUID, JsonNode> childPayloads = relationService.batchLoadChildPayloads(created.getId());
        assertThat(childPayloads).containsKey(objectId);

        // 6. CMMN Case Sentry E2E: start case in DRAFT, then patch status -> SUBMITTED to trigger underwritingTask
        JsonNode draftLoan = mapper.readTree("""
                {
                  "customer": { "name": "Pham Van D", "nationalId": "079092223334" },
                  "loan": { "amount": 200000000, "status": "DRAFT", "branchCode": "HCM_01" }
                }
                """);
        ObjInstance cmmnObj = objectService.createObject(new CreateObjectCommand(
                "LoanOrder", 1, draftLoan, "loanOrderCase", null, null, 20, AuditPolicy.DEFAULT
        ));

        List<Task> beforePatchTasks = cmmnTaskService.createTaskQuery()
                .caseInstanceId(cmmnObj.getCaseInstanceId())
                .list();
        assertThat(beforePatchTasks).extracting(Task::getTaskDefinitionKey).containsExactly("intakeTask");

        objectService.patchObject(
                cmmnObj.getId(),
                root -> {
                    ((ObjectNode) root.get("loan")).put("status", "SUBMITTED");
                    return root;
                },
                true,
                null,
                AuditPolicy.DEFAULT
        );

        List<Task> afterPatchTasks = cmmnTaskService.createTaskQuery()
                .caseInstanceId(cmmnObj.getCaseInstanceId())
                .list();
        assertThat(afterPatchTasks).extracting(Task::getTaskDefinitionKey)
                .containsExactlyInAnyOrder("intakeTask", "underwritingTask");
    }
}
