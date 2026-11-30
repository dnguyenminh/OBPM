package com.platform.bpm.app.diagnostics;

import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.FailureAnalyzer;
import org.springframework.core.env.Environment;

import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the raw PostgreSQL startup failure into an actionable message.
 *
 * <p>Without this analyzer a wrong port or wrong credentials surface as a stack trace of
 * {@code FlywaySqlUnableToConnectToDbException} ending in
 * {@code FATAL: password authentication failed for user "bpm_user"} - which is misleading when the
 * real cause is that <em>another</em> PostgreSQL instance is listening on the configured port.
 * The message below spells out the actual situation and the concrete commands that fix it.
 *
 * <p>The analyzer is registered in {@code META-INF/spring.factories}. Spring Boot instantiates it
 * with the {@link Environment} of the failing context, so the effective JDBC URL and user are
 * known even though the context never finished starting.
 */
public class DataSourceFailureAnalyzer implements FailureAnalyzer {

    private static final Pattern USER_IN_MESSAGE = Pattern.compile("user \"([^\"]+)\"");

    private final Environment environment;

    public DataSourceFailureAnalyzer(Environment environment) {
        this.environment = environment;
    }

    @Override
    public FailureAnalysis analyze(Throwable rootFailure) {
        DataSourceUnreachableException unreachable = findCause(rootFailure, DataSourceUnreachableException.class);
        if (unreachable != null) {
            return new FailureAnalysis(unreachable.description(), unreachable.action(), rootFailure);
        }

        SQLException sqlException = findCause(rootFailure, SQLException.class);
        if (sqlException == null) {
            return null;
        }
        String sqlState = sqlException.getSQLState();
        String message = sqlException.getMessage();
        if (!PostgresStartupHints.isConnectionProblem(sqlState, message)) {
            // Not a connection problem (e.g. a failing migration statement) - keep the stack trace.
            return null;
        }

        PostgresEndpoint endpoint = PostgresEndpoint.fromJdbcUrl(
                environment.getProperty("spring.datasource.url"));
        String username = environment.getProperty("spring.datasource.username");

        return new FailureAnalysis(
                describe(endpoint, username, sqlException, sqlState),
                act(endpoint, username, sqlState, message),
                rootFailure);
    }

    private String describe(PostgresEndpoint endpoint, String username, SQLException sqlException, String sqlState) {
        StringBuilder text = new StringBuilder("""
                The platform could not connect to PostgreSQL.
                """);
        if (endpoint != null) {
            text.append("\n  JDBC URL : ").append(endpoint.jdbcUrl()).append('\n');
            text.append("  Host     : ").append(endpoint.host()).append(':').append(endpoint.port()).append('\n');
        }
        if (username != null && !username.isBlank()) {
            text.append("  User     : ").append(username).append('\n');
        }
        text.append("  Error    : ").append(sqlException.getMessage());
        if (sqlState != null) {
            text.append(" (SQLState ").append(sqlState).append(')');
        }
        return text.toString();
    }

    private String act(PostgresEndpoint endpoint, String username, String sqlState, String message) {
        String user = username != null && !username.isBlank() ? username : userFromMessage(message);
        StringBuilder action = new StringBuilder();

        if (sqlState != null && sqlState.startsWith("28")) {
            action.append("The PostgreSQL server accepted the connection but rejected the credentials");
            if (user != null) {
                action.append(" of role \"").append(user).append('"');
            }
            action.append(".\nThat usually means a *different* PostgreSQL instance is listening on that port.\n\n");
        } else if (sqlState != null && sqlState.startsWith("3D")) {
            action.append("The PostgreSQL server is reachable but does not know the database");
            if (endpoint != null && !endpoint.database().isBlank()) {
                action.append(" \"").append(endpoint.database()).append('"');
            }
            action.append(".\nCreate it, or point DB_URL at an existing database.\n\n");
        } else {
            action.append("The PostgreSQL server could not be reached.\n\n");
        }

        if (endpoint != null) {
            action.append(PostgresStartupHints.startCommands(endpoint));
        } else {
            action.append("Start the database and point the platform at it:\n\n");
            action.append("    docker compose up -d postgres\n\n");
        }
        action.append(PostgresStartupHints.credentialsHint(user));
        return action.toString();
    }

    private static String userFromMessage(String message) {
        if (message == null) {
            return null;
        }
        Matcher matcher = USER_IN_MESSAGE.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static <E extends Throwable> E findCause(Throwable throwable, Class<E> type) {
        Throwable current = throwable;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }
}
