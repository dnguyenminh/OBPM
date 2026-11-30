package com.platform.bpm.app.diagnostics;

import org.junit.jupiter.api.Test;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.mock.env.MockEnvironment;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class DataSourceFailureAnalyzerTest {

    private final MockEnvironment environment = new MockEnvironment()
            .withProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/obpm")
            .withProperty("spring.datasource.username", "bpm_user");

    private final DataSourceFailureAnalyzer analyzer = new DataSourceFailureAnalyzer(environment);

    @Test
    void shouldExplainRejectedCredentials() {
        Throwable failure = new IllegalStateException("Application run failed",
                new SQLException("FATAL: password authentication failed for user \"bpm_user\"", "28P01"));

        FailureAnalysis analysis = analyzer.analyze(failure);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getDescription())
                .contains("could not connect to PostgreSQL")
                .contains("jdbc:postgresql://localhost:5432/obpm")
                .contains("bpm_user")
                .contains("SQLState 28P01");
        assertThat(analysis.getAction())
                .contains("rejected the credentials")
                .contains("docker compose up -d postgres")
                .contains("POSTGRES_PORT=5433")
                .contains("DB_USERNAME");
    }

    @Test
    void shouldExplainUnreachableServer() {
        Throwable failure = new IllegalStateException("Application run failed",
                new SQLException("Connection to localhost:5432 refused.", "08001"));

        FailureAnalysis analysis = analyzer.analyze(failure);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getAction()).contains("could not be reached").contains("docker compose up -d postgres");
    }

    @Test
    void shouldNotSuggestTheSamePortAsAlternative() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://localhost:5499/obpm")
                .withProperty("spring.datasource.username", "bpm_user");
        DataSourceFailureAnalyzer analyzer = new DataSourceFailureAnalyzer(environment);

        Throwable failure = new IllegalStateException("Application run failed",
                new SQLException("Connection to localhost:5499 refused.", "08001"));

        FailureAnalysis analysis = analyzer.analyze(failure);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getAction())
                .contains("listens on localhost:5499")
                .doesNotContain("POSTGRES_PORT=5499");
    }

    @Test
    void shouldExplainMissingDatabase() {
        Throwable failure = new IllegalStateException("Application run failed",
                new SQLException("FATAL: database \"obpm\" does not exist", "3D000"));

        FailureAnalysis analysis = analyzer.analyze(failure);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getAction()).contains("does not know the database").contains("obpm");
    }

    @Test
    void shouldIgnoreUnrelatedSqlFailures() {
        Throwable failure = new IllegalStateException("Application run failed",
                new SQLException("ERROR: relation \"platform.foo\" does not exist", "42P01"));

        assertThat(analyzer.analyze(failure)).isNull();
    }

    @Test
    void shouldIgnoreFailuresWithoutSqlException() {
        assertThat(analyzer.analyze(new IllegalStateException("boom"))).isNull();
    }

    @Test
    void shouldDescribeTheUnreachableExceptionRaisedByThePrecheck() {
        PostgresEndpoint endpoint =
                PostgresEndpoint.fromJdbcUrl("jdbc:postgresql://localhost:5432/obpm");
        Throwable failure = new IllegalStateException("Application run failed",
                new DataSourceUnreachableException(endpoint, new java.net.ConnectException("refused")));

        FailureAnalysis analysis = analyzer.analyze(failure);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getDescription()).contains("PostgreSQL is not reachable");
        assertThat(analysis.getAction()).contains("docker compose up -d postgres");
    }
}
