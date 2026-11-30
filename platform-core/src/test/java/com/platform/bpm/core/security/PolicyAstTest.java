package com.platform.bpm.core.security;

import com.platform.bpm.core.security.ConditionNode.And;
import com.platform.bpm.core.security.ConditionNode.Compare;
import com.platform.bpm.core.security.ConditionNode.Operator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyAstTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final SqlPolicyCompiler compiler = new SqlPolicyCompiler();
    private final InMemoryPolicyEvaluator evaluator = new InMemoryPolicyEvaluator();

    @Test
    void shouldCompileAbacAstToSafeParameterizedSql() {
        UserContext officer = new UserContext(
                "officer-01",
                Set.of("CREDIT_OFFICER"),
                Map.of("branchCode", "HCM_01", "approvalLimit", 500_000_000)
        );

        ConditionNode ast = new And(List.of(
                Compare.eqUserAttr("branch_code", "branchCode"),
                Compare.lteUserAttr("loan_amount", "approvalLimit")
        ));

        var compiled = compiler.compile(ast, officer);
        assertThat(compiled.whereClause()).contains("branch_code = :p_");
        assertThat(compiled.whereClause()).contains("loan_amount <= :p_");

        // Textual values are wrapped in SqlParameterValue (untyped literal) so PostgreSQL can
        // infer the column type; unwrap them to assert the original policy values.
        List<Object> policyValues = compiled.params().getValues().values().stream()
                .map(v -> (v instanceof SqlParameterValue spv) ? spv.getValue() : v)
                .toList();
        assertThat(policyValues).contains("HCM_01", 500_000_000);
    }

    @Test
    void shouldRejectSqlInjectionInFieldIdentifier() {
        UserContext user = new UserContext("u1", Set.of("USER"), Map.of());
        ConditionNode malicious = Compare.eq("branch_code; DROP TABLE obj_instance--", "HCM_01");

        assertThatThrownBy(() -> compiler.compile(malicious, user))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsafe SQL policy column identifier");
    }

    @Test
    void shouldEvaluateAbacInMemoryAtActionTimeAndSerializePolymorphicAst() {
        ConditionNode ast = new And(List.of(
                Compare.eqUserAttr("branch_code", "branchCode"),
                new Compare("loan_amount", Operator.LTE, null, "approvalLimit")
        ));

        String json = mapper.writeValueAsString(ast);
        ConditionNode roundTripped = mapper.readValue(json, ConditionNode.class);

        JsonNode payload = mapper.readTree("""
                {
                  "loan": { "amount": 350000000, "branchCode": "HCM_01" }
                }
                """);
        Map<String, String> expose = Map.of(
                "branch_code", "/loan/branchCode",
                "loan_amount", "/loan/amount"
        );

        UserContext allowed = new UserContext("u1", Set.of("CREDIT_OFFICER"),
                Map.of("branchCode", "HCM_01", "approvalLimit", 500_000_000));
        UserContext wrongBranch = new UserContext("u2", Set.of("CREDIT_OFFICER"),
                Map.of("branchCode", "HN_01", "approvalLimit", 500_000_000));
        UserContext overLimit = new UserContext("u3", Set.of("CREDIT_OFFICER"),
                Map.of("branchCode", "HCM_01", "approvalLimit", 100_000_000));

        assertThat(evaluator.evaluate(roundTripped, payload, allowed, expose)).isTrue();
        assertThat(evaluator.evaluate(roundTripped, payload, wrongBranch, expose)).isFalse();
        assertThat(evaluator.evaluate(roundTripped, payload, overLimit, expose)).isFalse();
    }
}
