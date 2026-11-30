package com.platform.bpm.connector;

import com.platform.bpm.connector.ConnectorModels.ConnectorEnvConfig;
import com.platform.bpm.connector.ConnectorModels.ConnectorRequest;
import com.platform.bpm.connector.ConnectorModels.ConnectorResponse;
import com.platform.bpm.connector.ConnectorModels.DeadletterRecord;
import com.platform.bpm.core.dispatch.SecretResolverPort;
import com.platform.bpm.core.tracing.TraceContextHelper;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Resilience4j-protected Connector Hub decoupling external integrations from BPMN/CMMN logic:
 * <ul>
 *   <li>Per-environment encrypted config ({@code platform.connector_env_config})</li>
 *   <li>CircuitBreaker + Retry + Bulkhead per connector key</li>
 *   <li>Idempotency-Key propagation &amp; replay deduplication</li>
 *   <li>Strict separation of business errors ({@link ConnectorBusinessException}) vs technical errors
 *       ({@link ConnectorTechnicalException} -&gt; durable deadletter table)</li>
 * </ul>
 */
@Service
public class ConnectorHubService {

    private static final Logger log = LoggerFactory.getLogger(ConnectorHubService.class);

    private final ConnectorConfigRepository configRepo;
    private final SecretResolverPort secretResolver;
    private final RestClient.Builder restClientBuilder;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final TraceContextHelper traceHelper;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final RetryRegistry retryRegistry;
    private final BulkheadRegistry bulkheadRegistry;

    public ConnectorHubService(
            ConnectorConfigRepository configRepo,
            SecretResolverPort secretResolver,
            RestClient.Builder restClientBuilder,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            TraceContextHelper traceHelper) {
        this.configRepo = configRepo;
        this.secretResolver = secretResolver;
        this.restClientBuilder = restClientBuilder;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.traceHelper = traceHelper;

        this.circuitBreakerRegistry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(50f)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .slidingWindowSize(10)
                .ignoreExceptions(ConnectorBusinessException.class)
                .build());

        this.retryRegistry = RetryRegistry.of(RetryConfig.custom()
                .maxAttempts(3)
                .waitDuration(Duration.ofMillis(250))
                .retryExceptions(ConnectorTechnicalException.class)
                .ignoreExceptions(ConnectorBusinessException.class)
                .build());

        this.bulkheadRegistry = BulkheadRegistry.ofDefaults();
    }

    public ConnectorResponse invoke(ConnectorRequest request) {
        ConnectorEnvConfig envConfig = configRepo.findActive(request.connectorKey(), request.envName())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Active connector config not found: %s [%s]".formatted(
                                request.connectorKey(), request.envName())));

        String idempotencyKey = (request.idempotencyKey() != null && !request.idempotencyKey().isBlank())
                ? request.idempotencyKey()
                : UUID.randomUUID().toString();

        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(envConfig.connectorKey());
        Retry retry = retryRegistry.retry(envConfig.connectorKey());
        Bulkhead bulkhead = bulkheadRegistry.bulkhead(envConfig.connectorKey());

        Supplier<ConnectorResponse> call = () -> executeHttp(envConfig, request, idempotencyKey);
        Supplier<ConnectorResponse> decorated = Bulkhead.decorateSupplier(
                bulkhead,
                CircuitBreaker.decorateSupplier(cb, Retry.decorateSupplier(retry, call))
        );

        try {
            return decorated.get();
        } catch (ConnectorBusinessException bizEx) {
            throw bizEx;
        } catch (Exception techEx) {
            log.warn("Connector call exhausted retries connector={}, env={}, idempotencyKey={}: {}",
                    request.connectorKey(), request.envName(), idempotencyKey, techEx.getMessage());
            recordDeadletter(request, idempotencyKey, techEx.getMessage());
            if (techEx instanceof ConnectorTechnicalException cte) {
                throw cte;
            }
            throw new ConnectorTechnicalException("Connector invocation failed: " + techEx.getMessage(), techEx);
        }
    }

    @Transactional
    public ConnectorResponse replayDeadletter(UUID deadletterId) {
        List<DeadletterRecord> rows = jdbcTemplate.query("""
                SELECT id, connector_key, env_name, idempotency_key, object_id,
                       http_method, path, request_payload, last_error, status, created_at
                FROM platform.connector_deadletter
                WHERE id = ? AND status = 'PENDING_REPLAY'
                """,
                (rs, rowNum) -> new DeadletterRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("connector_key"),
                        rs.getString("env_name"),
                        rs.getString("idempotency_key"),
                        rs.getObject("object_id", UUID.class),
                        rs.getString("http_method"),
                        rs.getString("path"),
                        rs.getString("request_payload") != null
                                ? objectMapper.readTree(rs.getString("request_payload"))
                                : null,
                        rs.getString("last_error"),
                        rs.getString("status"),
                        rs.getTimestamp("created_at").toInstant()
                ),
                deadletterId
        );

        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Deadletter entry not found or already replayed: " + deadletterId);
        }
        DeadletterRecord dl = rows.getFirst();

        ConnectorResponse response = invoke(new ConnectorRequest(
                dl.connectorKey(),
                dl.envName(),
                dl.httpMethod(),
                dl.path(),
                dl.idempotencyKey(), // Re-use original idempotency key to prevent duplicate execution at partner
                dl.objectId(),
                dl.requestPayload(),
                Map.of()
        ));

        jdbcTemplate.update("""
                UPDATE platform.connector_deadletter
                SET status = 'REPLAYED', updated_at = NOW()
                WHERE id = ?
                """, deadletterId);

        return response;
    }

    private ConnectorResponse executeHttp(
            ConnectorEnvConfig config,
            ConnectorRequest request,
            String idempotencyKey) {

        String url = joinUrl(config.baseUrl(), request.path());
        HttpMethod method = HttpMethod.valueOf(
                request.httpMethod() != null ? request.httpMethod().toUpperCase() : "POST");

        RestClient client = restClientBuilder.build();
        RestClient.RequestBodySpec spec = client.method(method)
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", idempotencyKey)
                .header("traceparent", traceHelper.currentTraceparent());

        applyAuthHeader(spec, config);
        if (config.defaultHeaders() != null) {
            config.defaultHeaders().forEach(spec::header);
        }
        if (request.headers() != null) {
            request.headers().forEach(spec::header);
        }

        if (request.body() != null && (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH)) {
            spec.body(objectMapper.writeValueAsString(request.body()));
        }

        try {
            ResponseEntity<String> entity = spec.retrieve()
                    .onStatus(status -> status.is4xxClientError()
                                    && status.value() != 408
                                    && status.value() != 429,
                            (req, res) -> {
                                int code = res.getStatusCode().value();
                                throw new ConnectorBusinessException(
                                        "CONNECTOR_HTTP_" + code,
                                        code,
                                        "External system rejected request with HTTP " + code
                                );
                            })
                    .onStatus(status -> status.is5xxServerError()
                                    || status.value() == 408
                                    || status.value() == 429,
                            (req, res) -> {
                                int code = res.getStatusCode().value();
                                throw new ConnectorTechnicalException(
                                        code,
                                        "Transient external error HTTP " + code
                                );
                            })
                    .toEntity(String.class);

            JsonNode parsedBody = (entity.getBody() != null && !entity.getBody().isBlank())
                    ? objectMapper.readTree(entity.getBody())
                    : objectMapper.nullNode();
            return new ConnectorResponse(entity.getStatusCode().value(), parsedBody, idempotencyKey);
        } catch (ConnectorBusinessException | ConnectorTechnicalException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw new ConnectorTechnicalException("Network/transport failure calling " + url, ex);
        }
    }

    private void applyAuthHeader(RestClient.RequestBodySpec spec, ConnectorEnvConfig config) {
        if (config.authType() == null || config.authType().isBlank() || "NONE".equalsIgnoreCase(config.authType())) {
            return;
        }
        String secret = secretResolver.resolve(config.authSecretEnc());
        if ("BEARER".equalsIgnoreCase(config.authType())) {
            spec.header("Authorization", "Bearer " + secret);
        } else if ("API_KEY".equalsIgnoreCase(config.authType())) {
            spec.header("X-API-Key", secret);
        }
    }

    private void recordDeadletter(ConnectorRequest request, String idempotencyKey, String errorMessage) {
        try {
            String payloadJson = request.body() != null ? objectMapper.writeValueAsString(request.body()) : null;
            String truncated = errorMessage != null && errorMessage.length() > 1000
                    ? errorMessage.substring(0, 1000)
                    : errorMessage;

            jdbcTemplate.update("""
                    INSERT INTO platform.connector_deadletter (
                        id, connector_key, env_name, idempotency_key, object_id,
                        http_method, path, request_payload, last_error, status, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, 'PENDING_REPLAY', ?, ?)
                    ON CONFLICT (connector_key, idempotency_key) DO UPDATE SET
                        last_error = EXCLUDED.last_error,
                        status = 'PENDING_REPLAY',
                        updated_at = EXCLUDED.updated_at
                    """,
                    UUID.randomUUID(),
                    request.connectorKey(),
                    request.envName(),
                    idempotencyKey,
                    request.objectId(),
                    request.httpMethod() != null ? request.httpMethod() : "POST",
                    request.path(),
                    payloadJson,
                    truncated,
                    Timestamp.from(Instant.now()),
                    Timestamp.from(Instant.now())
            );
        } catch (Exception ex) {
            log.error("Unable to persist connector deadletter for key={}: {}", idempotencyKey, ex.getMessage());
        }
    }

    private String joinUrl(String baseUrl, String path) {
        if (path == null || path.isBlank()) {
            return baseUrl;
        }
        if (baseUrl.endsWith("/") && path.startsWith("/")) {
            return baseUrl + path.substring(1);
        }
        if (!baseUrl.endsWith("/") && !path.startsWith("/")) {
            return baseUrl + "/" + path;
        }
        return baseUrl + path;
    }
}
