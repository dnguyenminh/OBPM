package com.platform.bpm.core.repo;

import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ClassDefRepository extends JpaRepository<ClassDef, UUID> {

    Optional<ClassDef> findByClassNameAndVersion(String className, int version);

    Optional<ClassDef> findTopByClassNameAndStatusOrderByVersionDesc(String className, ClassDefStatus status);

    List<ClassDef> findByClassNameOrderByVersionDesc(String className);
}
