package com.platform.bpm.app.diagnostics;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class DataSourcePrecheckTest {

    private final DataSource dataSource = mock(DataSource.class);

    @Test
    void shouldFailFastWhenNothingIsListening() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:" + closedPort + "/obpm");

        DataSourcePrecheck precheck = new DataSourcePrecheck(environment);

        assertThatThrownBy(() -> precheck.postProcessAfterInitialization(dataSource, "dataSource"))
                .isInstanceOf(DataSourceUnreachableException.class)
                .hasMessageContaining("127.0.0.1:" + closedPort);
    }

    @Test
    void shouldPassWhenTheServerIsListening() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            MockEnvironment environment = new MockEnvironment()
                    .withProperty("spring.datasource.url",
                            "jdbc:postgresql://127.0.0.1:" + socket.getLocalPort() + "/obpm");

            DataSourcePrecheck precheck = new DataSourcePrecheck(environment);

            assertThatCode(() -> precheck.postProcessAfterInitialization(dataSource, "dataSource"))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void shouldBeDisabledByProperty() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:" + closedPort + "/obpm")
                .withProperty("platform.datasource.precheck", "false");

        DataSourcePrecheck precheck = new DataSourcePrecheck(environment);

        assertThatCode(() -> precheck.postProcessAfterInitialization(dataSource, "dataSource"))
                .doesNotThrowAnyException();
    }

    @Test
    void shouldIgnoreNonPostgresDataSources() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:h2:mem:obpm");

        DataSourcePrecheck precheck = new DataSourcePrecheck(environment);

        assertThatCode(() -> precheck.postProcessAfterInitialization(dataSource, "dataSource"))
                .doesNotThrowAnyException();
    }
}
