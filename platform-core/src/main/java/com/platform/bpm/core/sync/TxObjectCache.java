package com.platform.bpm.core.sync;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Transaction-scoped payload cache bound to Spring's TransactionSynchronizationManager.
 * Eliminates duplicate DB queries for the same ObjInstance within a single Flowable/ObjectService transaction
 * and supports batch prefetching for parent-child relationships (preventing N+1 queries).
 */
@Component
public class TxObjectCache {

    private static final Object TX_CACHE_KEY = new Object();

    public Optional<JsonNode> getPayload(UUID objectId) {
        Map<UUID, JsonNode> cache = currentCacheIfActive();
        if (cache == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(cache.get(objectId));
    }

    public void putPayload(UUID objectId, JsonNode payload) {
        Map<UUID, JsonNode> cache = getOrCreateCache();
        if (cache != null && payload != null) {
            cache.put(objectId, payload.deepCopy());
        }
    }

    public JsonNode getOrLoad(UUID objectId, Function<UUID, JsonNode> loader) {
        Map<UUID, JsonNode> cache = getOrCreateCache();
        if (cache == null) {
            return loader.apply(objectId);
        }
        JsonNode cached = cache.get(objectId);
        if (cached != null) {
            return cached;
        }
        JsonNode loaded = loader.apply(objectId);
        if (loaded != null) {
            cache.put(objectId, loaded.deepCopy());
        }
        return loaded;
    }

    public Map<UUID, JsonNode> getOrLoadBatch(
            Collection<UUID> objectIds,
            Function<Set<UUID>, Map<UUID, JsonNode>> batchLoader) {
        if (objectIds == null || objectIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, JsonNode> cache = getOrCreateCache();
        Map<UUID, JsonNode> result = new LinkedHashMap<>();
        Set<UUID> missing = new LinkedHashSet<>();

        for (UUID id : objectIds) {
            JsonNode cached = cache != null ? cache.get(id) : null;
            if (cached != null) {
                result.put(id, cached);
            } else {
                missing.add(id);
            }
        }

        if (!missing.isEmpty()) {
            Map<UUID, JsonNode> loaded = batchLoader.apply(missing);
            if (loaded != null) {
                loaded.forEach((id, node) -> {
                    if (node != null) {
                        JsonNode copy = node.deepCopy();
                        result.put(id, copy);
                        if (cache != null) {
                            cache.put(id, copy);
                        }
                    }
                });
            }
        }
        return result;
    }

    public void evict(UUID objectId) {
        Map<UUID, JsonNode> cache = currentCacheIfActive();
        if (cache != null) {
            cache.remove(objectId);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, JsonNode> currentCacheIfActive() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return null;
        }
        return (Map<UUID, JsonNode>) TransactionSynchronizationManager.getResource(TX_CACHE_KEY);
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, JsonNode> getOrCreateCache() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return null;
        }
        Map<UUID, JsonNode> existing = (Map<UUID, JsonNode>) TransactionSynchronizationManager.getResource(TX_CACHE_KEY);
        if (existing != null) {
            return existing;
        }
        Map<UUID, JsonNode> created = new HashMap<>();
        TransactionSynchronizationManager.bindResource(TX_CACHE_KEY, created);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (TransactionSynchronizationManager.hasResource(TX_CACHE_KEY)) {
                    TransactionSynchronizationManager.unbindResource(TX_CACHE_KEY);
                }
            }
        });
        return created;
    }
}
