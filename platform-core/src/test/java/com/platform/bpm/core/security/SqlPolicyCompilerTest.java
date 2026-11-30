package com.platform.bpm.core.security;

import com.platform.bpm.core.security.ConditionNode.Compare;
import com.platform.bpm.core.security.ConditionNode.Operator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the PostgreSQL type-inference contract of the policy compiler: textual values coming from
 * HTTP headers must be bound as untyped literals, otherwise comparing a {@code NUMERIC} read-model
 * column with a header attribute fails with
 * {@code operator does not exist: numeric <= character varying}.
 */
class SqlPolicyCompilerTest {

    private final SqlPolicyCompiler compiler = new SqlPolicyCompiler();

    @Test
    void shouldBindTextualUserAttributesAsUntypedLiteralsSoPostgresInfersTheColumnType() {
        UserContext seniorApprover = new UserContext(
                "senior-01",
                Set.of("SENIOR_APPROVER"),
                Map.of("approvalLimit", "1000000000", "branchCode", "HCM_01"));

        var compiled = compiler.compile(
                new ConditionNode.And(List.of(
                        Compare.lteUserAttr("loan_amount", "approvalLimit"),
                        Compare.eqUserAttr("branch_code", "branchCode"))),
                seniorApprover);

        assertThat(compiled.whereClause()).contains("loan_amount <= :p_");
        assertThat(compiled.whereClause()).contains("branch_code = :p_");

        Map<String, Object> values = compiled.params().getValues();
        assertThat(values).hasSize(2);
        assertThat(values.values()).allMatch(SqlParameterValue.class::isInstance);

        SqlParameterValue numericLimit = values.values().stream()
                .map(SqlParameterValue.class::cast)
                .filter(v -> "1000000000".equals(v.getValue()))
                .findFirst()
                .orElseThrow();
        assertThat(numericLimit.getSqlType()).isEqualTo(Types.OTHER);
    }

    @Test
    void shouldExpandInOperatorIntoIndividualUntypedParameters() {
        UserContext user = new UserContext("u1", Set.of("USER"), Map.of());

        var compiled = compiler.compile(
                new Compare("branch_code", Operator.IN, List.of("HCM_01", "HN_01"), null),
                user);

        assertThat(compiled.whereClause()).contains("branch_code IN (:p_1_0, :p_1_1)");
        assertThat(compiled.params().getValues()).hasSize(2);
    }

    @Test
    void shouldPreserveUntypedBindingsWhenMergingIntoCallerParameterSource() {
        UserContext user = new UserContext("u1", Set.of("USER"), Map.of("approvalLimit", "500000000"));

        var compiled = compiler.compile(Compare.lteUserAttr("loan_amount", "approvalLimit"), user);

        MapSqlParameterSource target = new MapSqlParameterSource();
        compiled.mergeInto(target);

        assertThat(target.getParameterNames()).hasSize(1);
        String name = target.getParameterNames()[0];
        Object merged = target.getValue(name);
        assertThat(merged).isInstanceOf(SqlParameterValue.class);
        SqlParameterValue typed = (SqlParameterValue) merged;
        assertThat(typed.getSqlType()).isEqualTo(Types.OTHER);
        assertThat(typed.getValue()).isEqualTo("500000000");
    }

    @Test
    void shouldKeepTypedBindingsForNonTextualValues() {
        UserContext user = new UserContext("u1", Set.of("USER"), Map.of("approvalLimit", 500_000_000L));

        var compiled = compiler.compile(Compare.lteUserAttr("loan_amount", "approvalLimit"), user);

        assertThat(compiled.params().getValues().values()).containsExactly(500_000_000L);
    }
}
