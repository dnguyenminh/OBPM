package com.platform.bpm.app.diagnostics;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresEndpointTest {

    @Test
    void shouldParseHostPortAndDatabase() {
        PostgresEndpoint endpoint =
                PostgresEndpoint.fromJdbcUrl("jdbc:postgresql://localhost:5433/obpm");

        assertThat(endpoint).isNotNull();
        assertThat(endpoint.host()).isEqualTo("localhost");
        assertThat(endpoint.port()).isEqualTo(5433);
        assertThat(endpoint.database()).isEqualTo("obpm");
        assertThat(endpoint.isDefaultPort()).isFalse();
    }

    @Test
    void shouldDefaultToPort5432() {
        PostgresEndpoint endpoint = PostgresEndpoint.fromJdbcUrl("jdbc:postgresql://db/obpm");

        assertThat(endpoint).isNotNull();
        assertThat(endpoint.port()).isEqualTo(5432);
        assertThat(endpoint.isDefaultPort()).isTrue();
    }

    @Test
    void shouldIgnoreQueryParameters() {
        PostgresEndpoint endpoint =
                PostgresEndpoint.fromJdbcUrl("jdbc:postgresql://localhost:32801/testdb?loggerLevel=OFF");

        assertThat(endpoint).isNotNull();
        assertThat(endpoint.port()).isEqualTo(32801);
        assertThat(endpoint.database()).isEqualTo("testdb");
    }

    @Test
    void shouldIgnoreForeignDriversAndMultiHostUrls() {
        assertThat(PostgresEndpoint.fromJdbcUrl("jdbc:mysql://localhost:3306/obpm")).isNull();
        assertThat(PostgresEndpoint.fromJdbcUrl("jdbc:postgresql://host1:5432,host2:5433/obpm")).isNull();
        assertThat(PostgresEndpoint.fromJdbcUrl(null)).isNull();
    }
}
