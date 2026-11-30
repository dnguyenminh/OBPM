package com.platform.bpm.core.security;

import com.platform.bpm.core.security.ConditionNode.AlwaysTrue;
import com.platform.bpm.core.security.ConditionNode.And;
import com.platform.bpm.core.security.ConditionNode.Compare;
import com.platform.bpm.core.security.ConditionNode.Not;
import com.platform.bpm.core.security.ConditionNode.Operator;
import com.platform.bpm.core.security.ConditionNode.Or;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Compiles a {@link ConditionNode} AST into a parameterized PostgreSQL WHERE clause
 * with strict column-identifier validation (SQL injection proof).
 *
 * <p>Textual values are bound as <em>untyped</em> ("unknown") JDBC literals so PostgreSQL resolves
 * the parameter type from the comparison context. This keeps a single policy definition working
 * against heterogeneous read-model columns, e.g. {@code loan_amount <= '1000000000'} against a
 * {@code NUMERIC} column and {@code branch_code = 'HCM_01'} against a {@code VARCHAR} column,
 * instead of failing with {@code operator does not exist: numeric <= character varying}.
 */
@Component
public class SqlPolicyCompiler {

    private static final Pattern SAFE_COLUMN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");
    private final AtomicLong paramSequence = new AtomicLong(0);

    public record CompiledSql(String whereClause, MapSqlParameterSource params) {

        /**
         * Copies the compiled parameters into a caller-owned parameter source. Values keep their
         * {@link SqlParameterValue} wrapper, so the JDBC type hint (untyped "unknown" binding)
         * required for PostgreSQL type inference survives the merge.
         */
        public void mergeInto(MapSqlParameterSource target) {
            for (String name : params.getParameterNames()) {
                target.addValue(name, params.getValue(name));
            }
        }
    }

    public CompiledSql compile(ConditionNode node, UserContext user) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (node == null) {
            return new CompiledSql("1=1", params);
        }
        String clause = compileNode(node, user, params);
        return new CompiledSql(clause, params);
    }

    private String compileNode(ConditionNode node, UserContext user, MapSqlParameterSource params) {
        return switch (node) {
            case AlwaysTrue ignored -> "1=1";
            case And and -> {
                if (and.children().isEmpty()) {
                    yield "1=1";
                }
                List<String> parts = new ArrayList<>();
                for (ConditionNode child : and.children()) {
                    parts.add("(" + compileNode(child, user, params) + ")");
                }
                yield String.join(" AND ", parts);
            }
            case Or or -> {
                if (or.children().isEmpty()) {
                    yield "1=0";
                }
                List<String> parts = new ArrayList<>();
                for (ConditionNode child : or.children()) {
                    parts.add("(" + compileNode(child, user, params) + ")");
                }
                yield String.join(" OR ", parts);
            }
            case Not not -> "NOT (" + compileNode(not.child(), user, params) + ")";
            case Compare cmp -> compileCompare(cmp, user, params);
        };
    }

    private String compileCompare(Compare cmp, UserContext user, MapSqlParameterSource params) {
        String col = validateColumn(cmp.field());
        Operator op = cmp.op();

        if (op == Operator.IS_NULL) {
            return col + " IS NULL";
        }
        if (op == Operator.IS_NOT_NULL) {
            return col + " IS NOT NULL";
        }

        Object resolvedValue = resolveValue(cmp, user);
        if (resolvedValue == null) {
            // Unresolved dynamic user attribute or null comparison safely fails closed for ABAC
            return "1=0";
        }

        String paramName = "p_" + paramSequence.incrementAndGet();

        return switch (op) {
            case EQ -> {
                addParam(params, paramName, resolvedValue);
                yield col + " = :" + paramName;
            }
            case NEQ -> {
                addParam(params, paramName, resolvedValue);
                yield col + " <> :" + paramName;
            }
            case GT -> {
                addParam(params, paramName, resolvedValue);
                yield col + " > :" + paramName;
            }
            case GTE -> {
                addParam(params, paramName, resolvedValue);
                yield col + " >= :" + paramName;
            }
            case LT -> {
                addParam(params, paramName, resolvedValue);
                yield col + " < :" + paramName;
            }
            case LTE -> {
                addParam(params, paramName, resolvedValue);
                yield col + " <= :" + paramName;
            }
            case CONTAINS -> {
                addParam(params, paramName, "%" + String.valueOf(resolvedValue) + "%");
                yield col + " ILIKE :" + paramName;
            }
            case IN -> {
                Collection<?> values = (resolvedValue instanceof Collection<?> coll)
                        ? coll
                        : List.of(resolvedValue);
                if (values.isEmpty()) {
                    yield "1=0";
                }
                List<String> placeholders = new ArrayList<>();
                int valueIdx = 0;
                for (Object value : values) {
                    String valueParam = paramName + "_" + (valueIdx++);
                    addParam(params, valueParam, value);
                    placeholders.add(":" + valueParam);
                }
                yield col + " IN (" + String.join(", ", placeholders) + ")";
            }
            case IS_NULL, IS_NOT_NULL -> throw new IllegalStateException("Unreachable operator: " + op);
        };
    }

    /**
     * Binds a policy value as an <em>untyped</em> ("unknown") JDBC literal whenever it is textual.
     * PostgreSQL then resolves the parameter type from the comparison context, so the very same
     * policy works against {@code NUMERIC}, {@code VARCHAR} and {@code TIMESTAMPTZ} columns without
     * any explicit cast or client-side type guessing.
     */
    private void addParam(MapSqlParameterSource params, String name, Object value) {
        if (value instanceof String text) {
            params.addValue(name, new SqlParameterValue(Types.OTHER, text));
        } else {
            params.addValue(name, value);
        }
    }

    private Object resolveValue(Compare cmp, UserContext user) {
        if (cmp.userAttr() != null && !cmp.userAttr().isBlank()) {
            if ("userId".equals(cmp.userAttr())) {
                return user.userId();
            }
            return user.attribute(cmp.userAttr());
        }
        return cmp.value();
    }

    private String validateColumn(String field) {
        if (field == null || !SAFE_COLUMN.matcher(field).matches()) {
            throw new IllegalArgumentException("Unsafe SQL policy column identifier: " + field);
        }
        return field;
    }
}
