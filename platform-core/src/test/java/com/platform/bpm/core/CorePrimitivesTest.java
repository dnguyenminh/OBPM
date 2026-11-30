package com.platform.bpm.core;

import com.platform.bpm.core.audit.AuditModels.AuditMode;
import com.platform.bpm.core.audit.AuditModels.AuditPolicy;
import com.platform.bpm.core.audit.AuditModels.FieldDelta;
import com.platform.bpm.core.audit.AuditService;
import com.platform.bpm.core.dispatch.HmacSigner;
import com.platform.bpm.core.document.LocalFileDocumentStorageAdapter;
import com.platform.bpm.core.sla.BusinessCalendarService;
import com.platform.bpm.core.sla.SlaService;
import com.platform.bpm.core.sync.ExecutionGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CorePrimitivesTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void executionGuardShouldScopeInsideEngineState() {
        assertThat(ExecutionGuard.isInsideEngine()).isFalse();

        ExecutionGuard.runProtected(() -> assertThat(ExecutionGuard.isInsideEngine()).isTrue());

        assertThat(ExecutionGuard.isInsideEngine()).isFalse();
    }

    @Test
    void hmacSignerShouldSignAndVerifyPayload() {
        String secret = "super-secret-webhook-key";
        String ts = "1732944000";
        String body = "{\"event\":\"OBJECT_UPDATED\"}";

        String sig = HmacSigner.sign(secret, ts, body);
        assertThat(sig).startsWith("sha256=");
        assertThat(HmacSigner.verify(secret, ts, body, sig)).isTrue();
        assertThat(HmacSigner.verify(secret, ts, body + " ", sig)).isFalse();
        assertThat(HmacSigner.verify("wrong-secret", ts, body, sig)).isFalse();
    }

    @Test
    void auditServiceShouldComputeMaskedAndExcludedDeltas() {
        AuditService auditService = new AuditService(mock(JdbcTemplate.class), mapper);

        JsonNode before = mapper.readTree("""
                {
                  "customer": { "name": "Le Minh C", "nationalId": "079090555666", "secretPin": "1234" },
                  "loan": { "status": "DRAFT", "amount": 300000000 }
                }
                """);
        JsonNode after = mapper.readTree("""
                {
                  "customer": { "name": "Le Minh C", "nationalId": "079090999888", "secretPin": "9999" },
                  "loan": { "status": "SUBMITTED", "amount": 350000000 }
                }
                """);

        AuditPolicy policy = new AuditPolicy(
                Map.of(
                        "$.customer.nationalId", AuditMode.MASKED,
                        "$.customer.secretPin", AuditMode.EXCLUDED
                ),
                Map.of()
        );

        List<FieldDelta> deltas = auditService.computeDeltas("$", before, after, policy);
        assertThat(deltas).extracting(FieldDelta::path)
                .containsExactlyInAnyOrder("$.customer.nationalId", "$.loan.status", "$.loan.amount")
                .doesNotContain("$.customer.secretPin", "$.customer.name");

        FieldDelta nationalIdDelta = deltas.stream()
                .filter(d -> "$.customer.nationalId".equals(d.path()))
                .findFirst()
                .orElseThrow();
        assertThat(nationalIdDelta.before()).isEqualTo("********5666");
        assertThat(nationalIdDelta.after()).isEqualTo("********9888");
    }

    @Test
    void businessCalendarShouldSkipWeekendsAndSlaShouldEscalateUrgency() {
        BusinessCalendarService cal = new BusinessCalendarService("Asia/Ho_Chi_Minh", "08:30", "17:30");
        // Friday 16:30 + 2 business hours => Monday 09:30 (skips Saturday & Sunday)
        Instant fridayAfternoon = ZonedDateTime.parse("2026-11-27T16:30:00+07:00").toInstant();
        Instant deadline = cal.addBusinessDuration(fridayAfternoon, Duration.ofHours(2));
        Instant expectedMonday = ZonedDateTime.parse("2026-11-30T09:30:00+07:00").toInstant();
        assertThat(deadline).isEqualTo(expectedMonday);

        SlaService slaService = new SlaService(mock(JdbcTemplate.class), cal, null, mapper);
        Instant now = Instant.now();
        int normal = slaService.computeUrgencyScore(20, now.plus(Duration.ofDays(3)), now);
        int imminent = slaService.computeUrgencyScore(20, now.plus(Duration.ofMinutes(30)), now);
        int breached = slaService.computeUrgencyScore(20, now.minus(Duration.ofHours(2)), now);

        assertThat(normal).isLessThan(imminent);
        assertThat(imminent).isLessThan(breached);
        assertThat(breached).isGreaterThanOrEqualTo(100);
    }

    @Test
    void localDocumentStorageShouldComputeSha256AndRoundTripBytes(@TempDir Path tempDir) throws Exception {
        LocalFileDocumentStorageAdapter adapter = new LocalFileDocumentStorageAdapter(tempDir.toString(), "test-bucket");
        byte[] content = "Loan collateral contract binary data".getBytes(StandardCharsets.UTF_8);

        var stored = adapter.store("obj-1", "COLLATERAL_DOC", "contract.pdf", "application/pdf",
                new ByteArrayInputStream(content));

        assertThat(stored.size()).isEqualTo(content.length);
        assertThat(stored.sha256Hex()).hasSize(64);

        try (var in = adapter.load(stored.bucket(), stored.objectKey())) {
            assertThat(in.readAllBytes()).isEqualTo(content);
        }
    }
}
