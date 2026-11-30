package com.platform.bpm.core.schema;

import com.platform.bpm.core.entity.ClassDef;
import com.platform.bpm.core.entity.ClassDefStatus;
import com.platform.bpm.core.repo.ClassDefRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SchemaMergerAndValidatorTest {

    private ClassDefRepository classDefRepo;
    private ObjectMapper mapper;
    private SchemaMerger merger;
    private SchemaValidatorService validator;

    @BeforeEach
    void setUp() {
        classDefRepo = mock(ClassDefRepository.class);
        mapper = JsonMapper.builder().build();
        merger = new SchemaMerger(classDefRepo, mapper);
        validator = new SchemaValidatorService(merger);

        ClassDef workObject = new ClassDef();
        workObject.setClassName("WorkObject");
        workObject.setVersion(1);
        workObject.setStatus(ClassDefStatus.PUBLISHED);
        workObject.setJsonSchema(mapper.readTree("""
                {
                  "type": "object",
                  "properties": {
                    "customer": {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string", "minLength": 1 }
                      },
                      "required": ["name"]
                    }
                  },
                  "required": ["customer"]
                }
                """));
        workObject.setExposeMapping(mapper.readTree("""
                { "customer_name": "/customer/name" }
                """));

        ClassDef loanOrder = new ClassDef();
        loanOrder.setClassName("LoanOrder");
        loanOrder.setVersion(1);
        loanOrder.setParentClass("WorkObject");
        loanOrder.setStatus(ClassDefStatus.PUBLISHED);
        loanOrder.setJsonSchema(mapper.readTree("""
                {
                  "type": "object",
                  "properties": {
                    "loan": {
                      "type": "object",
                      "properties": {
                        "amount": { "type": "number", "minimum": 1 },
                        "status": { "type": "string", "enum": ["DRAFT", "SUBMITTED"] }
                      },
                      "required": ["amount", "status"]
                    }
                  },
                  "required": ["loan"]
                }
                """));
        loanOrder.setExposeMapping(mapper.readTree("""
                { "loan_amount": "/loan/amount", "loan_status": "/loan/status" }
                """));

        when(classDefRepo.findByClassNameAndVersion("LoanOrder", 1)).thenReturn(Optional.of(loanOrder));
        when(classDefRepo.findTopByClassNameAndStatusOrderByVersionDesc("WorkObject", ClassDefStatus.PUBLISHED))
                .thenReturn(Optional.of(workObject));
    }

    @Test
    void shouldMergeParentAndChildSchemaAndExposeMapping() {
        var merged = merger.merge("LoanOrder", 1);

        assertThat(merged.inheritanceChain()).containsExactly("WorkObject:v1", "LoanOrder:v1");
        assertThat(merged.mergedExposeMapping())
                .containsEntry("customer_name", "/customer/name")
                .containsEntry("loan_amount", "/loan/amount")
                .containsEntry("loan_status", "/loan/status");
        assertThat(merged.mergedJsonSchema().at("/properties/customer/properties/name/type").asString())
                .isEqualTo("string");
        assertThat(merged.mergedJsonSchema().at("/properties/loan/properties/amount/type").asString())
                .isEqualTo("number");
    }

    @Test
    void shouldValidateValidPayloadAndRejectInvalidPayload() {
        JsonNode validPayload = mapper.readTree("""
                {
                  "customer": { "name": "Nguyen Van A" },
                  "loan": { "amount": 250000000, "status": "SUBMITTED" }
                }
                """);
        validator.validate("LoanOrder", 1, validPayload);

        JsonNode invalidPayload = mapper.readTree("""
                {
                  "customer": { "name": "Nguyen Van A" },
                  "loan": { "amount": -10, "status": "UNKNOWN" }
                }
                """);
        List<String> dryRunErrors = validator.validateDryRun("LoanOrder", 1, invalidPayload);
        assertThat(dryRunErrors).isNotEmpty();

        assertThatThrownBy(() -> validator.validate("LoanOrder", 1, invalidPayload))
                .isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void shouldDetectCyclicInheritance() {
        ClassDef a = new ClassDef();
        a.setClassName("ClassA");
        a.setVersion(1);
        a.setParentClass("ClassB");
        a.setStatus(ClassDefStatus.PUBLISHED);
        a.setJsonSchema(mapper.createObjectNode());

        ClassDef b = new ClassDef();
        b.setClassName("ClassB");
        b.setVersion(1);
        b.setParentClass("ClassA");
        b.setStatus(ClassDefStatus.PUBLISHED);
        b.setJsonSchema(mapper.createObjectNode());

        when(classDefRepo.findByClassNameAndVersion("ClassA", 1)).thenReturn(Optional.of(a));
        when(classDefRepo.findTopByClassNameAndStatusOrderByVersionDesc("ClassB", ClassDefStatus.PUBLISHED))
                .thenReturn(Optional.of(b));
        when(classDefRepo.findTopByClassNameAndStatusOrderByVersionDesc("ClassA", ClassDefStatus.PUBLISHED))
                .thenReturn(Optional.of(a));

        assertThatThrownBy(() -> merger.merge("ClassA", 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cyclic inheritance");
    }
}
