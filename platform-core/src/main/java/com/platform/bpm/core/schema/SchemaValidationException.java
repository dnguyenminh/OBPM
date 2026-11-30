package com.platform.bpm.core.schema;

import java.util.List;

public class SchemaValidationException extends RuntimeException {

    private final String className;
    private final int schemaVersion;
    private final List<String> violations;

    public SchemaValidationException(String className, int schemaVersion, List<String> violations) {
        super("Schema validation failed for %s v%d: %s".formatted(className, schemaVersion, String.join("; ", violations)));
        this.className = className;
        this.schemaVersion = schemaVersion;
        this.violations = List.copyOf(violations);
    }

    public String getClassName() {
        return className;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public List<String> getViolations() {
        return violations;
    }
}
