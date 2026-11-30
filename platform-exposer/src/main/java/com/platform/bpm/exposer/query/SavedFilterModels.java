package com.platform.bpm.exposer.query;

import com.platform.bpm.core.security.ConditionNode;

import java.time.Instant;
import java.util.UUID;

public final class SavedFilterModels {

    private SavedFilterModels() {
    }

    public record SavedFilter(
            UUID id,
            String ownerUserId,
            String className,
            String filterName,
            String isSharedRole,
            ConditionNode filterAst,
            String sortBy,
            String sortDir,
            Instant updatedAt
    ) {
    }

    public record SaveFilterRequest(
            String className,
            String filterName,
            String isSharedRole,
            ConditionNode filterAst,
            String sortBy,
            String sortDir
    ) {
    }

    public record GetNextWorkResult(
            boolean claimed,
            String taskId,
            UUID objectId,
            String message
    ) {
    }
}
