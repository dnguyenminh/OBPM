package com.platform.bpm.core.security;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;

/**
 * Policy & Filter AST supporting both SQL push-down compilation (Read Model / Worklist)
 * and in-memory action-time evaluation (Write Model / PEP).
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ConditionNode.AlwaysTrue.class, name = "TRUE"),
        @JsonSubTypes.Type(value = ConditionNode.And.class, name = "AND"),
        @JsonSubTypes.Type(value = ConditionNode.Or.class, name = "OR"),
        @JsonSubTypes.Type(value = ConditionNode.Not.class, name = "NOT"),
        @JsonSubTypes.Type(value = ConditionNode.Compare.class, name = "COMPARE")
})
public sealed interface ConditionNode
        permits ConditionNode.AlwaysTrue,
        ConditionNode.And,
        ConditionNode.Or,
        ConditionNode.Not,
        ConditionNode.Compare {

    enum Operator {
        EQ,
        NEQ,
        GT,
        GTE,
        LT,
        LTE,
        IN,
        CONTAINS,
        IS_NULL,
        IS_NOT_NULL
    }

    record AlwaysTrue() implements ConditionNode {
    }

    record And(List<ConditionNode> children) implements ConditionNode {
        public And {
            children = children != null ? List.copyOf(children) : List.of();
        }
    }

    record Or(List<ConditionNode> children) implements ConditionNode {
        public Or {
            children = children != null ? List.copyOf(children) : List.of();
        }
    }

    record Not(ConditionNode child) implements ConditionNode {
    }

    /**
     * Compares an object field (flat exposed column in SQL or JSON path in memory)
     * against either a static literal {@code value} or a dynamic user attribute {@code userAttr}.
     */
    record Compare(
            String field,
            Operator op,
            Object value,
            String userAttr
    ) implements ConditionNode {

        public static Compare eq(String field, Object value) {
            return new Compare(field, Operator.EQ, value, null);
        }

        public static Compare eqUserAttr(String field, String userAttr) {
            return new Compare(field, Operator.EQ, null, userAttr);
        }

        public static Compare lteUserAttr(String field, String userAttr) {
            return new Compare(field, Operator.LTE, null, userAttr);
        }
    }
}
