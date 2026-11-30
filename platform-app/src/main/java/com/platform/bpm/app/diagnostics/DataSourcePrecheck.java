package com.platform.bpm.app.diagnostics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Fails fast - with an actionable message - when the configured PostgreSQL host is not reachable.
 *
 * <p>Without this check the application dies deep inside Flyway with a stack trace and a misleading
 * {@code password authentication failed} message, even when the real problem is that the database
 * has not been started yet or that another PostgreSQL instance occupies the port.
 *
 * <p>The check is a plain TCP connect, so it never sends credentials and never touches the schema.
 * It runs while the {@code DataSource} bean is created - which is after the environment (including
 * test-container overrides) is final, but before Flyway opens the first connection. It is skipped
 * when {@code platform.datasource.precheck=false}.
 */
@Component
public class DataSourcePrecheck implements BeanPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(DataSourcePrecheck.class);
    private static final int CONNECT_TIMEOUT_MS = 2_000;

    private final Environment environment;

    public DataSourcePrecheck(Environment environment) {
        this.environment = environment;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof DataSource && isEnabled()) {
            checkReachability();
        }
        return bean;
    }

    private boolean isEnabled() {
        return environment.getProperty("platform.datasource.precheck", Boolean.class, Boolean.TRUE);
    }

    private void checkReachability() {
        PostgresEndpoint endpoint = PostgresEndpoint.fromJdbcUrl(environment.getProperty("spring.datasource.url"));
        if (endpoint == null) {
            return;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), CONNECT_TIMEOUT_MS);
            log.info("PostgreSQL precheck: {}:{} is reachable", endpoint.host(), endpoint.port());
        } catch (Exception e) {
            throw new DataSourceUnreachableException(endpoint, e);
        }
    }
}
