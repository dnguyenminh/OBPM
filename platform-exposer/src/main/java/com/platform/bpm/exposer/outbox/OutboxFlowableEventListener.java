package com.platform.bpm.exposer.outbox;

import com.platform.bpm.core.entity.ObjInstance;
import com.platform.bpm.core.repo.ObjInstanceRepository;
import org.flowable.common.engine.api.delegate.event.AbstractFlowableEventListener;
import org.flowable.common.engine.api.delegate.event.FlowableEngineEntityEvent;
import org.flowable.common.engine.api.delegate.event.FlowableEngineEventType;
import org.flowable.common.engine.api.delegate.event.FlowableEvent;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Listens to Flowable runtime task/process lifecycle events (TASK_CREATED, TASK_ASSIGNED,
 * TASK_COMPLETED, PROCESS_COMPLETED) and pushes the associated {@code objectId} into
 * {@link OutboxCoalescingBuffer} so Read Models ({@code platform.idx_*}) stay synchronized
 * even when mutations happen inside Flowable rather than through ObjectService.
 */
@Component
public class OutboxFlowableEventListener extends AbstractFlowableEventListener {

    private static final Logger log = LoggerFactory.getLogger(OutboxFlowableEventListener.class);
    private static final Set<FlowableEngineEventType> MONITORED_TYPES = Set.of(
            FlowableEngineEventType.TASK_CREATED,
            FlowableEngineEventType.TASK_ASSIGNED,
            FlowableEngineEventType.TASK_COMPLETED,
            FlowableEngineEventType.PROCESS_COMPLETED,
            FlowableEngineEventType.PROCESS_CANCELLED
    );

    private final OutboxCoalescingBuffer outboxBuffer;
    private final ObjInstanceRepository objRepo;

    public OutboxFlowableEventListener(
            OutboxCoalescingBuffer outboxBuffer,
            ObjInstanceRepository objRepo) {
        this.outboxBuffer = outboxBuffer;
        this.objRepo = objRepo;
    }

    @Override
    public void onEvent(FlowableEvent event) {
        if (!(event.getType() instanceof FlowableEngineEventType engineType)
                || !MONITORED_TYPES.contains(engineType)) {
            return;
        }
        if (!(event instanceof FlowableEngineEntityEvent entityEvent)) {
            return;
        }

        try {
            Optional<ObjInstance> objOpt = resolveObject(entityEvent);
            objOpt.ifPresent(obj -> {
                if (engineType == FlowableEngineEventType.PROCESS_COMPLETED) {
                    obj.setCaseState("COMPLETED");
                    objRepo.save(obj);
                } else if (engineType == FlowableEngineEventType.PROCESS_CANCELLED) {
                    obj.setCaseState("TERMINATED");
                    objRepo.save(obj);
                }
                outboxBuffer.enqueue(obj.getId(), obj.getClassName(), obj.getCaseInstanceId(), engineType.name());
            });
        } catch (Exception ex) {
            log.debug("Could not sync Flowable event {} to Outbox: {}", engineType, ex.getMessage());
        }
    }

    private Optional<ObjInstance> resolveObject(FlowableEngineEntityEvent event) {
        Object entity = event.getEntity();
        if (entity instanceof Task task) {
            Object rawObjId = task.getProcessVariables() != null ? task.getProcessVariables().get("objectId") : null;
            if (rawObjId != null) {
                Optional<ObjInstance> byId = tryFindByUuid(String.valueOf(rawObjId));
                if (byId.isPresent()) {
                    return byId;
                }
            }
            if (task.getScopeId() != null) {
                Optional<ObjInstance> byCase = objRepo.findByCaseInstanceId(task.getScopeId());
                if (byCase.isPresent()) {
                    return byCase;
                }
            }
        }
        if (event.getProcessInstanceId() != null) {
            return objRepo.findByProcessInstanceId(event.getProcessInstanceId());
        }
        return Optional.empty();
    }

    private Optional<ObjInstance> tryFindByUuid(String raw) {
        try {
            return objRepo.findById(UUID.fromString(raw));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    @Override
    public boolean isFailOnException() {
        return false;
    }
}
