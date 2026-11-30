package com.platform.bpm.app.diagnostics;

/**
 * Thrown during startup when the configured PostgreSQL host cannot be reached at all.
 *
 * <p>Without it the application dies deep inside Flyway with a stack trace and a misleading
 * message, even though the real problem is simply that the database is not running (or that the
 * configured port belongs to a different server).
 */
public class DataSourceUnreachableException extends IllegalStateException {

    private final transient PostgresEndpoint endpoint;

    public DataSourceUnreachableException(PostgresEndpoint endpoint, Throwable cause) {
        super("PostgreSQL is not reachable at " + endpoint.host() + ":" + endpoint.port() + ".", cause);
        this.endpoint = endpoint;
    }

    PostgresEndpoint endpoint() {
        return endpoint;
    }

    String description() {
        return """
                The platform could not start because PostgreSQL is not reachable.

                  JDBC URL : %s
                  Host     : %s:%d
                """.formatted(endpoint.jdbcUrl(), endpoint.host(), endpoint.port());
    }

    String action() {
        return PostgresStartupHints.startCommands(endpoint);
    }
}
