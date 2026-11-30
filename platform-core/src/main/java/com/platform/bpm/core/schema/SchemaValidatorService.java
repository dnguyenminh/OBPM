package com.platform.bpm.core.schema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.platform.bpm.core.schema.SchemaMerger.MergedClassSchema;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Validates ObjInstance JSONB payloads against inherited & merged JSON Schemas (Draft 2020-12).
 * Compiles and caches schemas per (className, version).
 */
@Service
public class SchemaValidatorService {

    private record SchemaCacheKey(String className, int version) {
    }

    private final SchemaMerger schemaMerger;
    private final SchemaRegistry schemaRegistry;
    private final ConcurrentMap<SchemaCacheKey, Schema> schemaCache = new ConcurrentHashMap<>();

    public SchemaValidatorService(SchemaMerger schemaMerger) {
        this.schemaMerger = schemaMerger;
        this.schemaRegistry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    }

    public void validate(String className, int schemaVersion, JsonNode payload) {
        List<String> violations = validateDryRun(className, schemaVersion, payload);
        if (!violations.isEmpty()) {
            throw new SchemaValidationException(className, schemaVersion, violations);
        }
    }

    public List<String> validateDryRun(String className, int schemaVersion, JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return List.of("Payload must not be null");
        }
        Schema schema = schemaCache.computeIfAbsent(
                new SchemaCacheKey(className, schemaVersion),
                key -> compileSchema(key.className(), key.version())
        );
        List<Error> errors = schema.validate(payload);
        return errors.stream()
                .map(err -> err.getInstanceLocation() + ": " + err.getMessage())
                .toList();
    }

    public void evictCache(String className, int schemaVersion) {
        schemaCache.remove(new SchemaCacheKey(className, schemaVersion));
    }

    public void evictAll() {
        schemaCache.clear();
    }

    private Schema compileSchema(String className, int schemaVersion) {
        MergedClassSchema merged = schemaMerger.merge(className, schemaVersion);
        return schemaRegistry.getSchema(merged.mergedJsonSchema());
    }
}
