package com.platform.bpm.connector;

import com.platform.bpm.connector.ConnectorModels.ConnectorEnvConfig;
import com.platform.bpm.connector.ConnectorModels.ConnectorRequest;
import com.platform.bpm.core.dispatch.DefaultSecretResolver;
import com.platform.bpm.core.tracing.TraceContextHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ConnectorHubServiceTest {

    private ConnectorConfigRepository configRepo;
    private JdbcTemplate jdbcTemplate;
    private ObjectMapper mapper;
    private RestClient.Builder restClientBuilder;
    private MockRestServiceServer mockServer;
    private ConnectorHubService hubService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        configRepo = mock(ConnectorConfigRepository.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        mapper = JsonMapper.builder().build();
        restClientBuilder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(restClientBuilder).build();

        ObjectProvider<io.micrometer.tracing.Tracer> emptyTracer = mock(ObjectProvider.class);
        TraceContextHelper traceHelper = new TraceContextHelper(emptyTracer);
        DefaultSecretResolver secretResolver = new DefaultSecretResolver(new MockEnvironment());

        hubService = new ConnectorHubService(
                configRepo,
                secretResolver,
                restClientBuilder,
                jdbcTemplate,
                mapper,
                traceHelper
        );

        ConnectorEnvConfig cfg = new ConnectorEnvConfig(
                UUID.randomUUID(),
                "CREDIT_BUREAU",
                "dev",
                "https://bureau.example.com",
                "BEARER",
                "plain:test-token",
                5000,
                3,
                Map.of("X-Client", "obpm"),
                true
        );
        when(configRepo.findActive("CREDIT_BUREAU", "dev")).thenReturn(Optional.of(cfg));
    }

    @Test
    void shouldInvokeExternalApiWithBearerAndIdempotencyKey() {
        mockServer.expect(requestTo("https://bureau.example.com/v1/score"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-token"))
                .andExpect(header("Idempotency-Key", "idem-1"))
                .andExpect(header("X-Client", "obpm"))
                .andRespond(withSuccess("{\"score\":780}", MediaType.APPLICATION_JSON));

        var response = hubService.invoke(new ConnectorRequest(
                "CREDIT_BUREAU", "dev", "POST", "/v1/score", "idem-1",
                UUID.randomUUID(), mapper.readTree("{\"nationalId\":\"079090555666\"}"), Map.of()
        ));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body().get("score").intValue()).isEqualTo(780);
        mockServer.verify();
    }

    @Test
    void shouldClassify4xxAsNonRetryableBusinessError() {
        mockServer.expect(requestTo("https://bureau.example.com/v1/score"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_CONTENT));

        assertThatThrownBy(() -> hubService.invoke(new ConnectorRequest(
                "CREDIT_BUREAU", "dev", "POST", "/v1/score", "idem-biz",
                UUID.randomUUID(), mapper.createObjectNode(), Map.of()
        )))
                .isInstanceOf(ConnectorBusinessException.class)
                .hasMessageContaining("422");

        mockServer.verify();
    }

    @Test
    void shouldRetryTechnicalErrorsAndPersistToDeadletter() {
        mockServer.expect(requestTo("https://bureau.example.com/v1/score"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        mockServer.expect(requestTo("https://bureau.example.com/v1/score"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        mockServer.expect(requestTo("https://bureau.example.com/v1/score"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> hubService.invoke(new ConnectorRequest(
                "CREDIT_BUREAU", "dev", "POST", "/v1/score", "idem-503",
                UUID.randomUUID(), mapper.createObjectNode(), Map.of()
        )))
                .isInstanceOf(ConnectorTechnicalException.class);

        verify(jdbcTemplate, times(1)).update(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        mockServer.verify();
    }
}
