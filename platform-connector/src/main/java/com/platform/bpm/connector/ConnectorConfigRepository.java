package com.platform.bpm.connector;

import com.platform.bpm.connector.ConnectorModels.ConnectorEnvConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ConnectorConfigRepository {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ConnectorConfigRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public Optional<ConnectorEnvConfig> findActive(String connectorKey, String envName) {
        List<ConnectorEnvConfig> rows = jdbcTemplate.query("""
                SELECT id, connector_key, env_name, base_url, auth_type, auth_secret_enc,
                       timeout_ms, max_retries, default_headers, is_active
                FROM platform.connector_env_config
                WHERE connector_key = ? AND env_name = ? AND is_active = TRUE
                """, this::mapRow, connectorKey, envName);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public void upsert(ConnectorEnvConfig config) {
        String headersJson = objectMapper.writeValueAsString(
                config.defaultHeaders() != null ? config.defaultHeaders() : Map.of());
        jdbcTemplate.update("""
                INSERT INTO platform.connector_env_config (
                    id, connector_key, env_name, base_url, auth_type, auth_secret_enc,
                    timeout_ms, max_retries, default_headers, is_active
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (connector_key, env_name) DO UPDATE SET
                    base_url = EXCLUDED.base_url,
                    auth_type = EXCLUDED.auth_type,
                    auth_secret_enc = EXCLUDED.auth_secret_enc,
                    timeout_ms = EXCLUDED.timeout_ms,
                    max_retries = EXCLUDED.max_retries,
                    default_headers = EXCLUDED.default_headers,
                    is_active = EXCLUDED.is_active,
                    updated_at = NOW()
                """,
                config.id() != null ? config.id() : UUID.randomUUID(),
                config.connectorKey(),
                config.envName(),
                config.baseUrl(),
                config.authType(),
                config.authSecretEnc(),
                config.timeoutMs(),
                config.maxRetries(),
                headersJson,
                config.active()
        );
    }

    private ConnectorEnvConfig mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawHeaders = rs.getString("default_headers");
        Map<String, String> headers = (rawHeaders == null || rawHeaders.isBlank())
                ? Map.of()
                : objectMapper.readValue(rawHeaders, STRING_MAP);
        return new ConnectorEnvConfig(
                rs.getObject("id", UUID.class),
                rs.getString("connector_key"),
                rs.getString("env_name"),
                rs.getString("base_url"),
                rs.getString("auth_type"),
                rs.getString("auth_secret_enc"),
                rs.getInt("timeout_ms"),
                rs.getInt("max_retries"),
                headers,
                rs.getBoolean("is_active")
        );
    }
}
