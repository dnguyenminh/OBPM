package com.platform.bpm.core.repo;

import com.platform.bpm.core.entity.ObjInstance;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ObjInstanceRepository extends JpaRepository<ObjInstance, UUID> {

    Optional<ObjInstance> findByCaseInstanceId(String caseInstanceId);

    Optional<ObjInstance> findByProcessInstanceId(String processInstanceId);

    List<ObjInstance> findByClassNameAndSchemaVersionAndCaseState(
            String className,
            int schemaVersion,
            String caseState
    );
}
