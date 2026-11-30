package com.platform.bpm.core.security;

import com.platform.bpm.core.security.ConditionNode.AlwaysTrue;
import com.platform.bpm.core.security.ConditionNode.And;
import com.platform.bpm.core.security.ConditionNode.Compare;
import com.platform.bpm.core.security.ConditionNode.Not;
import com.platform.bpm.core.security.ConditionNode.Operator;
import com.platform.bpm.core.security.ConditionNode.Or;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;

/**
 * Policy Enforcement Point (PEP) evaluator that executes {@link ConditionNode} directly
 * against the authoritative Write Model JSONB payload to prevent TOCTOU and IDOR attacks.
 */
@Component
public class InMemoryPolicyEvaluator {

    public boolean evaluate(
            ConditionNode node,
            JsonNode payload,
            UserContext user,
            Map<String, String> exposeMapping) {
        if (node == null) {
            return true;
        }
        return switch (node) {
            case AlwaysTrue ignored -> true;
            case And and -> and.children().stream()
                    .allMatch(child -> evaluate(child, payload, user, exposeMapping));
            case Or or -> !or.children().isEmpty() && or.children().stream()
                    .anyMatch(child -> evaluate(child, payload, user, exposeMapping));
            case Not not -> !evaluate(not.child(), payload, user, exposeMapping);
            case Compare cmp -> evaluateCompare(cmp, payload, user, exposeMapping);
        };
    }

    private boolean evaluateCompare(
            Compare cmp,
            JsonNode payload,
            UserContext user,
            Map<String, String> exposeMapping) {

        JsonNode fieldNode = resolveFieldNode(cmp.field(), payload, exposeMapping);
        boolean isNull = fieldNode == null || fieldNode.isMissingNode() || fieldNode.isNull();

        if (cmp.op() == Operator.IS_NULL) {
            return isNull;
        }
        if (cmp.op() == Operator.IS_NOT_NULL) {
            return !isNull;
        }
        if (isNull) {
            return false;
        }

        Object expected = resolveExpected(cmp, user);
        if (expected == null) {
            return false;
        }

        Object actual = extractPrimitive(fieldNode);
        return switch (cmp.op()) {
            case EQ -> equalsSmart(actual, expected);
            case NEQ -> !equalsSmart(actual, expected);
            case GT -> compareSmart(actual, expected) > 0;
            case GTE -> compareSmart(actual, expected) >= 0;
            case LT -> compareSmart(actual, expected) < 0;
            case LTE -> compareSmart(actual, expected) <= 0;
            case CONTAINS -> actual != null
                    && String.valueOf(actual).toLowerCase().contains(String.valueOf(expected).toLowerCase());
            case IN -> {
                if (expected instanceof Collection<?> coll) {
                    yield coll.stream().anyMatch(item -> equalsSmart(actual, item));
                }
                yield equalsSmart(actual, expected);
            }
            case IS_NULL, IS_NOT_NULL -> false;
        };
    }

    private JsonNode resolveFieldNode(String field, JsonNode payload, Map<String, String> exposeMapping) {
        if (payload == null || field == null || field.isBlank()) {
            return null;
        }
        String pointer = null;
        if (exposeMapping != null && exposeMapping.containsKey(field)) {
            pointer = exposeMapping.get(field);
        } else if (field.startsWith("/")) {
            pointer = field;
        } else if (field.contains(".")) {
            pointer = "/" + field.replace('.', '/');
        } else {
            JsonNode direct = payload.get(field);
            if (direct != null) {
                return direct;
            }
            pointer = "/" + field;
        }

        if (pointer.startsWith("$.")) {
            pointer = "/" + pointer.substring(2).replace('.', '/');
        } else if (!pointer.startsWith("/")) {
            pointer = "/" + pointer.replace('.', '/');
        }
        return payload.at(pointer);
    }

    private Object resolveExpected(Compare cmp, UserContext user) {
        if (cmp.userAttr() != null && !cmp.userAttr().isBlank()) {
            if ("userId".equals(cmp.userAttr())) {
                return user.userId();
            }
            return user.attribute(cmp.userAttr());
        }
        return cmp.value();
    }

    private Object extractPrimitive(JsonNode node) {
        if (node.isString()) {
            return node.asString();
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.toString();
    }

    private boolean equalsSmart(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return Objects.equals(actual, expected);
        }
        BigDecimal numA = toBigDecimalOrNull(actual);
        BigDecimal numB = toBigDecimalOrNull(expected);
        if (numA != null && numB != null) {
            return numA.compareTo(numB) == 0;
        }
        return String.valueOf(actual).equals(String.valueOf(expected));
    }

    private int compareSmart(Object actual, Object expected) {
        BigDecimal numA = toBigDecimalOrNull(actual);
        BigDecimal numB = toBigDecimalOrNull(expected);
        if (numA != null && numB != null) {
            return numA.compareTo(numB);
        }
        return String.valueOf(actual).compareTo(String.valueOf(expected));
    }

    private BigDecimal toBigDecimalOrNull(Object value) {
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (value instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
