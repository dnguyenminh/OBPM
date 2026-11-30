package com.platform.bpm.flowable.el;

import com.platform.bpm.flowable.service.ObjectService;
import org.flowable.common.engine.impl.javax.el.ELContext;
import org.flowable.variable.api.delegate.VariableScope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SafeObjectViewAndElResolverTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void safeObjectViewShouldSupportNestedAccessNullSafetyAndStreamLambdas() {
        JsonNode payload = mapper.readTree("""
                {
                  "loan": { "amount": 750000000, "status": "SUBMITTED" },
                  "collaterals": [
                    { "type": "REAL_ESTATE", "value": 900000000 },
                    { "type": "VEHICLE", "value": 250000000 }
                  ]
                }
                """);

        Map<String, Object> view = (Map<String, Object>) SafeObjectView.wrap(payload);
        Map<String, Object> loan = (Map<String, Object>) view.get("loan");
        assertThat(loan.get("amount")).isEqualTo(750000000);
        assertThat(loan.get("missingField")).isNull();

        List<Map<String, Object>> collaterals = (List<Map<String, Object>>) view.get("collaterals");
        long highValueCount = collaterals.stream()
                .filter(c -> ((Number) c.get("value")).longValue() > 500_000_000L)
                .count();
        assertThat(highValueCount).isEqualTo(1L);
    }

    @Test
    void dynamicObjectElResolverShouldResolveReadOnlyObjFromVariableScope() {
        ObjectService objectService = mock(ObjectService.class);
        Map<String, Object> fakeView = Map.of("loan", Map.of("status", "SUBMITTED"));
        when(objectService.loadProjection("obj-123")).thenReturn(fakeView);

        DynamicObjectELResolver resolver = new DynamicObjectELResolver(objectService);

        VariableScope scope = mock(VariableScope.class);
        when(scope.hasVariable("objectId")).thenReturn(true);
        when(scope.getVariable("objectId")).thenReturn("obj-123");

        ELContext elContext = mock(ELContext.class);
        when(elContext.getContext(VariableScope.class)).thenReturn(scope);

        Object resolved = resolver.getValue(elContext, null, "obj");
        assertThat(resolved).isSameAs(fakeView);
        assertThat(resolver.isReadOnly(elContext, null, "obj")).isTrue();

        assertThatThrownBy(() -> resolver.setValue(elContext, null, "obj", "mutated"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
