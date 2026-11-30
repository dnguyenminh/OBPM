package com.platform.bpm.core.schema;

import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import com.platform.bpm.core.repo.ClassDefRepository;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Walks class inheritance hierarchy (e.g. LoanOrder -> WorkObject) and deep-merges
 * JSON Schema properties, required fields, and CQRS expose_mapping definitions.
 */
@Component
public class SchemaMerger {

    public record MergedClassSchema(
            String className,
            int version,
            ObjectNode mergedJsonSchema,
            Map<String, String> mergedExposeMapping,
            List<String> inheritanceChain
    ) {
    }

    private final ClassDefRepository classDefRepository;
    private final ObjectMapper objectMapper;

    public SchemaMerger(ClassDefRepository classDefRepository, ObjectMapper objectMapper) {
        this.classDefRepository = classDefRepository;
        this.objectMapper = objectMapper;
    }

    public MergedClassSchema merge(String className, int version) {
        ClassDef leaf = classDefRepository.findByClassNameAndVersion(className, version)
                .orElseThrow(() -> new IllegalArgumentException(
                        "ClassDef not found: " + className + " v" + version));

        List<ClassDef> hierarchyBottomUp = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        ClassDef current = leaf;

        while (current != null) {
            if (!visited.add(current.getClassName())) {
                throw new IllegalStateException("Cyclic inheritance detected for class: " + current.getClassName());
            }
            hierarchyBottomUp.add(current);
            String currentClassName = current.getClassName();
            String parentName = current.getParentClass();
            if (parentName == null || parentName.isBlank()) {
                break;
            }
            current = classDefRepository
                    .findTopByClassNameAndStatusOrderByVersionDesc(parentName, ClassDefStatus.PUBLISHED)
                    .or(() -> classDefRepository.findByClassNameOrderByVersionDesc(parentName).stream().findFirst())
                    .orElseThrow(() -> new IllegalStateException(
                            "Parent ClassDef not found: " + parentName + " (referenced by " + currentClassName + ")"));
        }

        Collections.reverse(hierarchyBottomUp);

        ObjectNode mergedSchema = objectMapper.createObjectNode();
        mergedSchema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        mergedSchema.put("type", "object");

        ObjectNode mergedProperties = objectMapper.createObjectNode();
        Set<String> mergedRequired = new LinkedHashSet<>();
        Map<String, String> mergedExpose = new LinkedHashMap<>();
        List<String> chain = new ArrayList<>();

        for (ClassDef def : hierarchyBottomUp) {
            chain.add(def.getClassName() + ":v" + def.getVersion());
            JsonNode schemaNode = def.getJsonSchema();
            if (schemaNode != null && schemaNode.isObject()) {
                mergeSchemaInto(mergedSchema, mergedProperties, mergedRequired, (ObjectNode) schemaNode);
            }
            JsonNode exposeNode = def.getExposeMapping();
            if (exposeNode != null && exposeNode.isObject()) {
                for (Map.Entry<String, JsonNode> entry : exposeNode.properties()) {
                    if (entry.getValue() != null && entry.getValue().isString()) {
                        mergedExpose.put(entry.getKey(), entry.getValue().asString());
                    }
                }
            }
        }

        mergedSchema.put("title", leaf.getClassName());
        mergedSchema.set("properties", mergedProperties);
        if (!mergedRequired.isEmpty()) {
            ArrayNode reqArray = objectMapper.createArrayNode();
            mergedRequired.forEach(reqArray::add);
            mergedSchema.set("required", reqArray);
        }

        return new MergedClassSchema(
                leaf.getClassName(),
                leaf.getVersion(),
                mergedSchema,
                Collections.unmodifiableMap(mergedExpose),
                List.copyOf(chain)
        );
    }

    private void mergeSchemaInto(
            ObjectNode targetRoot,
            ObjectNode targetProps,
            Set<String> targetRequired,
            ObjectNode source) {

        JsonNode propsNode = source.get("properties");
        if (propsNode != null && propsNode.isObject()) {
            for (Map.Entry<String, JsonNode> entry : propsNode.properties()) {
                String key = entry.getKey();
                JsonNode incoming = entry.getValue();
                JsonNode existing = targetProps.get(key);
                if (existing != null && existing.isObject() && incoming.isObject()) {
                    targetProps.set(key, deepMergeObjects((ObjectNode) existing, (ObjectNode) incoming));
                } else {
                    targetProps.set(key, incoming.deepCopy());
                }
            }
        }

        JsonNode reqNode = source.get("required");
        if (reqNode != null && reqNode.isArray()) {
            for (JsonNode item : reqNode) {
                if (item.isString()) {
                    targetRequired.add(item.asString());
                }
            }
        }

        if (source.has("additionalProperties")) {
            targetRoot.set("additionalProperties", source.get("additionalProperties").deepCopy());
        }
    }

    private ObjectNode deepMergeObjects(ObjectNode base, ObjectNode override) {
        ObjectNode result = base.deepCopy();
        for (Map.Entry<String, JsonNode> entry : override.properties()) {
            String key = entry.getKey();
            JsonNode overrideVal = entry.getValue();
            JsonNode baseVal = result.get(key);
            if ("required".equals(key) && baseVal != null && baseVal.isArray() && overrideVal.isArray()) {
                Set<String> reqs = new LinkedHashSet<>();
                baseVal.forEach(n -> {
                    if (n.isString()) reqs.add(n.asString());
                });
                overrideVal.forEach(n -> {
                    if (n.isString()) reqs.add(n.asString());
                });
                ArrayNode merged = objectMapper.createArrayNode();
                reqs.forEach(merged::add);
                result.set(key, merged);
            } else if (baseVal != null && baseVal.isObject() && overrideVal.isObject()) {
                result.set(key, deepMergeObjects((ObjectNode) baseVal, (ObjectNode) overrideVal));
            } else {
                result.set(key, overrideVal.deepCopy());
            }
        }
        return result;
    }
}
