package com.platform.bpm.flowable.el;

import tools.jackson.databind.JsonNode;

import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable, null-safe Map/List projection over a Jackson 3 {@link JsonNode}.
 * <p>
 * Designed for Flowable 8 EL expressions: supports nested property traversal
 * ({@code ${obj.loan.amount > 500000000}}), Java Streams & Lambdas
 * ({@code ${obj.collaterals.stream().filter(c -> c.value > 100000).count() > 0}}),
 * and safe {@code null} returns on missing fields without exposing mutable JsonNode state.
 */
public final class SafeObjectView {

    private SafeObjectView() {
    }

    public static Object wrap(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            return new JsonObjectMap(node);
        }
        if (node.isArray()) {
            return new JsonArrayList(node);
        }
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isInt()) {
            return node.intValue();
        }
        if (node.isLong()) {
            return node.longValue();
        }
        if (node.isFloatingPointNumber() || node.isBigDecimal()) {
            return node.decimalValue();
        }
        if (node.isBigInteger()) {
            return node.bigIntegerValue();
        }
        return node.asString();
    }

    static final class JsonObjectMap extends AbstractMap<String, Object> {

        private final JsonNode node;

        JsonObjectMap(JsonNode node) {
            this.node = node;
        }

        @Override
        public Object get(Object key) {
            if (key == null) {
                return null;
            }
            return wrap(node.get(String.valueOf(key)));
        }

        @Override
        public boolean containsKey(Object key) {
            return key != null && node.has(String.valueOf(key));
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Set<Entry<String, Object>> entries = new LinkedHashSet<>();
            for (Map.Entry<String, JsonNode> prop : node.properties()) {
                entries.add(new SimpleImmutableEntry<>(prop.getKey(), wrap(prop.getValue())));
            }
            return Collections.unmodifiableSet(entries);
        }

        @Override
        public int size() {
            return node.size();
        }
    }

    static final class JsonArrayList extends AbstractList<Object> {

        private final JsonNode arrayNode;

        JsonArrayList(JsonNode arrayNode) {
            this.arrayNode = arrayNode;
        }

        @Override
        public Object get(int index) {
            return wrap(arrayNode.get(index));
        }

        @Override
        public int size() {
            return arrayNode.size();
        }
    }
}
