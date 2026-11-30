package com.platform.bpm.exposer.outbox;

import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import com.platform.bpm.core.schema.SchemaMerger;
import com.platform.bpm.core.sla.SlaService;
import com.platform.bpm.core.sla.SlaService.SlaSnapshot;
import com.platform.bpm.core.tracing.TraceContextHelper;
import org.flowable.cmmn.api.CmmnTaskService;
import org.flowable.engine.TaskService;
import org.flowable.identitylink.api.IdentityLink;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/**
 * CQRS Outbox Exposer Worker: claims {@code PENDING} rows from {@code platform.outbox_event}
 * using {@code FOR UPDATE SKIP LOCKED}, runs concurrently on Java 21 Virtual Threads,
 * and projects Write Model JSONB + Flowable active task assignments + SLA metrics
 * into flat Read Model tables ({@code platform.idx_<classname>}).
 */
@Component
public class OutboxExposerWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxExposerWorker.class);
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");
    private static final int MAX_RETRIES = 5;

    public record OutboxEventRow(
            long id,
            UUID objectId,
            String className,
            String caseInstanceId,
            String eventType,
            int retryCount,
            String traceparent
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final TransactionTemplate txTemplate;
    private final ObjInstanceRepository objRepo;
    private final SchemaMerger schemaMerger;
    private final SlaService slaService;
    private final TraceContextHelper traceHelper;
    private final ObjectProvider<TaskService> bpmnTaskServiceProvider;
    private final ObjectProvider<CmmnTaskService> cmmnTaskServiceProvider;
    private final Semaphore concurrencyPermit;
    private final boolean enabled;

    public OutboxExposerWorker(
            JdbcTemplate jdbcTemplate,
            NamedParameterJdbcTemplate namedJdbc,
            TransactionTemplate txTemplate,
            ObjInstanceRepository objRepo,
            SchemaMerger schemaMerger,
            SlaService slaService,
            TraceContextHelper traceHelper,
            ObjectProvider<TaskService> bpmnTaskServiceProvider,
            ObjectProvider<CmmnTaskService> cmmnTaskServiceProvider,
            @Value("${platform.exposer.max-concurrency:12}") int maxConcurrency,
            @Value("${platform.exposer.worker-enabled:true}") boolean enabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.namedJdbc = namedJdbc;
        this.txTemplate = txTemplate;
        this.objRepo = objRepo;
        this.schemaMerger = schemaMerger;
        this.slaService = slaService;
        this.traceHelper = traceHelper;
        this.bpmnTaskServiceProvider = bpmnTaskServiceProvider;
        this.cmmnTaskServiceProvider = cmmnTaskServiceProvider;
        this.concurrencyPermit = new Semaphore(Math.max(1, maxConcurrency));
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${platform.exposer.poll-interval-ms:500}")
    public void pollAndExpose() {
        if (!enabled) {
            return;
        }
        processBatchOnce(100);
    }

    public int processBatchOnce(int batchLimit) {
        List<OutboxEventRow> batch = claimBatch(batchLimit);
        if (batch == null || batch.isEmpty()) {
            return 0;
        }

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (OutboxEventRow event : batch) {
                executor.submit(() -> traceHelper.runInChildSpan(
                        event.traceparent(),
                        "exposer.project." + event.className(),
                        Map.of("outbox.id", String.valueOf(event.id()), "object.id", event.objectId().toString()),
                        () -> {
                            concurrencyPermit.acquireUninterruptibly();
                            try {
                                exposeObjectNow(event.objectId());
                                markSent(event.id());
                            } catch (Exception ex) {
                                log.warn("Failed to expose objectId={} (eventId={}): {}",
                                        event.objectId(), event.id(), ex.getMessage());
                                scheduleRetryOrDead(event, ex.getMessage());
                            } finally {
                                concurrencyPermit.release();
                            }
                        }
                ));
            }
        }
        return batch.size();
    }

    public void exposeObjectNow(UUID objectId) {
        Optional<ObjInstance> opt = objRepo.findById(objectId);
        if (opt.isEmpty()) {
            return;
        }
        ObjInstance entity = opt.get();
        String tableName = resolveFlatTableName(entity.getClassName());
        if (!flatTableExists(tableName)) {
            log.debug("Flat read-model table platform.{} does not exist; skipping projection for {}",
                    tableName, entity.getClassName());
            return;
        }

        Map<String, String> exposeMapping = schemaMerger
                .merge(entity.getClassName(), entity.getSchemaVersion())
                .mergedExposeMapping();

        TaskAssignments assignments = collectActiveAssignments(entity);
        SlaSnapshot sla = slaService.computeSnapshot(entity.getId());

        Map<String, Object> columns = new LinkedHashMap<>();
        columns.put("object_id", entity.getId());
        columns.put("class_name", entity.getClassName());
        columns.put("schema_version", entity.getSchemaVersion());
        columns.put("case_instance_id", entity.getCaseInstanceId());
        columns.put("case_state", entity.getCaseState());
        columns.put("active_assignees", assignments.assignees().toArray(String[]::new));
        columns.put("active_candidate_groups", assignments.candidateGroups().toArray(String[]::new));
        columns.put("urgency_score", sla.urgencyScore());
        columns.put("next_sla_deadline", sla.nextDeadline() != null ? Timestamp.from(sla.nextDeadline()) : null);
        columns.put("updated_at", Timestamp.from(entity.getUpdatedAt() != null ? entity.getUpdatedAt() : Instant.now()));

        JsonNode payload = entity.getPayload();
        for (Map.Entry<String, String> mapEntry : exposeMapping.entrySet()) {
            String col = mapEntry.getKey();
            if (!SAFE_IDENT.matcher(col).matches()) {
                continue;
            }
            Object val = extractJsonValue(payload, mapEntry.getValue());
            columns.put(col, val);
        }

        upsertFlatRow(tableName, columns);
    }

    @Scheduled(cron = "${platform.exposer.purge-cron:0 30 3 * * *}")
    public int purgeOldSentEvents() {
        if (!enabled) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        return jdbcTemplate.update("""
                DELETE FROM platform.outbox_event
                WHERE status = 'SENT' AND updated_at < ?
                """, Timestamp.from(cutoff));
    }

    private List<OutboxEventRow> claimBatch(int limit) {
        String sql = """
                WITH due AS (
                    SELECT id
                    FROM platform.outbox_event
                    WHERE status IN ('PENDING', 'FAILED')
                      AND next_attempt_at <= NOW()
                    ORDER BY next_attempt_at ASC, id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE platform.outbox_event e
                SET status = 'PROCESSING', updated_at = NOW()
                FROM due
                WHERE e.id = due.id
                RETURNING e.id, e.object_id, e.class_name, e.case_instance_id,
                          e.event_type, e.retry_count, e.traceparent
                """;

        return txTemplate.execute(status -> jdbcTemplate.query(sql, (ResultSet rs, int rowNum) ->
                new OutboxEventRow(
                        rs.getLong("id"),
                        rs.getObject("object_id", UUID.class),
                        rs.getString("class_name"),
                        rs.getString("case_instance_id"),
                        rs.getString("event_type"),
                        rs.getInt("retry_count"),
                        rs.getString("traceparent")
                ), limit));
    }

    private void upsertFlatRow(String tableName, Map<String, Object> columns) {
        validateIdentifier(tableName);
        List<String> colNames = new ArrayList<>(columns.keySet());
        List<String> placeholders = new ArrayList<>();
        List<String> updates = new ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        for (String col : colNames) {
            validateIdentifier(col);
            if ("active_assignees".equals(col) || "active_candidate_groups".equals(col)) {
                placeholders.add("CAST(:" + col + " AS text[])");
            } else {
                placeholders.add(":" + col);
            }
            if (!"object_id".equals(col)) {
                updates.add(col + " = EXCLUDED." + col);
            }
            params.addValue(col, columns.get(col));
        }

        String sql = """
                INSERT INTO platform.%s (%s)
                VALUES (%s)
                ON CONFLICT (object_id) DO UPDATE SET %s
                """.formatted(
                tableName,
                String.join(", ", colNames),
                String.join(", ", placeholders),
                String.join(", ", updates)
        );
        namedJdbc.update(sql, params);
    }

    private record TaskAssignments(Set<String> assignees, Set<String> candidateGroups) {
    }

    private TaskAssignments collectActiveAssignments(ObjInstance entity) {
        Set<String> assignees = new LinkedHashSet<>();
        Set<String> groups = new LinkedHashSet<>();
        String businessKey = entity.getId().toString();

        TaskService bpmnTaskService = bpmnTaskServiceProvider.getIfAvailable();
        if (bpmnTaskService != null) {
            try {
                List<Task> bpmnTasks = bpmnTaskService.createTaskQuery()
                        .processInstanceBusinessKey(businessKey)
                        .active()
                        .list();
                for (Task task : bpmnTasks) {
                    if (task.getAssignee() != null && !task.getAssignee().isBlank()) {
                        assignees.add(task.getAssignee());
                    }
                    for (IdentityLink link : bpmnTaskService.getIdentityLinksForTask(task.getId())) {
                        if ("candidate".equalsIgnoreCase(link.getType()) && link.getGroupId() != null) {
                            groups.add(link.getGroupId());
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Unable to inspect BPMN tasks for {}: {}", businessKey, ex.getMessage());
            }
        }

        CmmnTaskService cmmnTaskService = cmmnTaskServiceProvider.getIfAvailable();
        if (cmmnTaskService != null && entity.getCaseInstanceId() != null && !entity.getCaseInstanceId().isBlank()) {
            try {
                List<Task> cmmnTasks = cmmnTaskService.createTaskQuery()
                        .caseInstanceId(entity.getCaseInstanceId())
                        .active()
                        .list();
                for (Task task : cmmnTasks) {
                    if (task.getAssignee() != null && !task.getAssignee().isBlank()) {
                        assignees.add(task.getAssignee());
                    }
                    for (IdentityLink link : cmmnTaskService.getIdentityLinksForTask(task.getId())) {
                        if ("candidate".equalsIgnoreCase(link.getType()) && link.getGroupId() != null) {
                            groups.add(link.getGroupId());
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Unable to inspect CMMN tasks for case {}: {}", entity.getCaseInstanceId(), ex.getMessage());
            }
        }

        return new TaskAssignments(assignees, groups);
    }

    private Object extractJsonValue(JsonNode payload, String path) {
        if (payload == null || path == null || path.isBlank()) {
            return null;
        }
        String pointer = path.startsWith("$.")
                ? "/" + path.substring(2).replace('.', '/')
                : (path.startsWith("/") ? path : "/" + path.replace('.', '/'));

        JsonNode target = payload.at(pointer);
        if (target == null || target.isMissingNode() || target.isNull()) {
            return null;
        }
        if (target.isString()) {
            return target.asString();
        }
        if (target.isIntegralNumber()) {
            return target.longValue();
        }
        if (target.isNumber()) {
            return target.decimalValue();
        }
        if (target.isBoolean()) {
            return target.booleanValue();
        }
        return target.toString();
    }

    public static String resolveFlatTableName(String className) {
        String sanitized = className.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        return "idx_" + sanitized;
    }

    private boolean flatTableExists(String tableName) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM information_schema.tables
                WHERE table_schema = 'platform' AND table_name = ?
                """, Integer.class, tableName);
        return count != null && count > 0;
    }

    private void markSent(long id) {
        jdbcTemplate.update("""
                UPDATE platform.outbox_event
                SET status = 'SENT', last_error = NULL, updated_at = NOW()
                WHERE id = ?
                """, id);
    }

    private void scheduleRetryOrDead(OutboxEventRow event, String errorMessage) {
        int nextRetry = event.retryCount() + 1;
        String err = errorMessage != null && errorMessage.length() > 1000
                ? errorMessage.substring(0, 1000)
                : errorMessage;

        if (nextRetry >= MAX_RETRIES) {
            jdbcTemplate.update("""
                    UPDATE platform.outbox_event
                    SET status = 'DEAD', retry_count = ?, last_error = ?, updated_at = NOW()
                    WHERE id = ?
                    """, nextRetry, err, event.id());
            return;
        }
        long delaySec = (long) (5 * Math.pow(2, event.retryCount()));
        Instant nextAttempt = Instant.now().plusSeconds(delaySec);
        jdbcTemplate.update("""
                UPDATE platform.outbox_event
                SET status = 'FAILED', retry_count = ?, next_attempt_at = ?, last_error = ?, updated_at = NOW()
                WHERE id = ?
                """, nextRetry, Timestamp.from(nextAttempt), err, event.id());
    }

    private void validateIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENT.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe SQL identifier: " + identifier);
        }
    }
}
