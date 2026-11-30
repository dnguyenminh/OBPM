package com.platform.bpm.app.web;

import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import com.platform.bpm.core.repo.ClassDefRepository;
import com.platform.bpm.core.schema.SchemaMerger;
import com.platform.bpm.core.schema.SchemaMerger.MergedClassSchema;
import com.platform.bpm.core.schema.SchemaValidatorService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * Metadata-as-Code & Sandbox endpoints for managing {@link ClassDef} inheritance schemas
 * and dry-run validating sample payloads before promotion.
 */
@RestController
@RequestMapping("/api/v1/metadata/classes")
public class MetadataController {

    public record UpsertClassDefRequest(
            String className,
            int version,
            String parentClass,
            JsonNode jsonSchema,
            JsonNode exposeMapping,
            ClassDefStatus status
    ) {
    }

    private final ClassDefRepository classDefRepo;
    private final SchemaMerger schemaMerger;
    private final SchemaValidatorService validatorService;

    public MetadataController(
            ClassDefRepository classDefRepo,
            SchemaMerger schemaMerger,
            SchemaValidatorService validatorService) {
        this.classDefRepo = classDefRepo;
        this.schemaMerger = schemaMerger;
        this.validatorService = validatorService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ClassDef registerClassDef(@RequestBody UpsertClassDefRequest req) {
        ClassDef def = classDefRepo.findByClassNameAndVersion(req.className(), req.version())
                .orElseGet(ClassDef::new);
        if (def.getId() != null && def.getStatus() == ClassDefStatus.PUBLISHED) {
            throw new IllegalArgumentException(
                    "Published ClassDef %s v%d is immutable; create a new version instead."
                            .formatted(req.className(), req.version()));
        }
        def.setClassName(req.className());
        def.setVersion(req.version());
        def.setParentClass(req.parentClass());
        def.setJsonSchema(req.jsonSchema());
        def.setExposeMapping(req.exposeMapping());
        def.setStatus(req.status() != null ? req.status() : ClassDefStatus.DRAFT);

        ClassDef saved = classDefRepo.save(def);
        validatorService.evictCache(saved.getClassName(), saved.getVersion());
        return saved;
    }

    @GetMapping("/{className}/{version}/merged")
    public MergedClassSchema getMergedSchema(@PathVariable String className, @PathVariable int version) {
        return schemaMerger.merge(className, version);
    }

    @PostMapping("/{className}/{version}/validate")
    public Map<String, Object> dryRunValidate(
            @PathVariable String className,
            @PathVariable int version,
            @RequestBody JsonNode samplePayload) {
        List<String> violations = validatorService.validateDryRun(className, version, samplePayload);
        return Map.of(
                "valid", violations.isEmpty(),
                "className", className,
                "version", version,
                "violations", violations
        );
    }
}
