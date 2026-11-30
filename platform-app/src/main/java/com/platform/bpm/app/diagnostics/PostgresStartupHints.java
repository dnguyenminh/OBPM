package com.platform.bpm.app.diagnostics;

import java.util.Locale;

/**
 * Actionable "how do I fix it" instructions for a PostgreSQL that cannot be reached.
 *
 * <p>Kept in one place so that both the startup pre-check and the failure analyzer give the same
 * advice - the platform is useless without its database, and the default PostgreSQL port is
 * frequently occupied by another local instance.
 */
final class PostgresStartupHints {

    private PostgresStartupHints() {
    }

    static String startCommands(PostgresEndpoint endpoint) {
        if (!endpoint.isDefaultPort()) {
            // A non-default port was requested explicitly - keep it and just say what is missing.
            return """
                    Start the bundled database and make sure it listens on %s:%d:

                        docker compose up -d postgres

                    then run the platform with:

                        .\\gradlew.bat :platform-app:bootRun --args="--spring.profiles.active=local --spring.datasource.url=%s"
                    """.formatted(endpoint.host(), endpoint.port(), endpoint.jdbcUrl());
        }
        return """
                Start the bundled database:

                    docker compose up -d postgres

                If port %d is already taken by another local PostgreSQL, use a free port instead:

                    # PowerShell
                    $env:POSTGRES_PORT=5433; docker compose up -d postgres
                    .\\gradlew.bat :platform-app:bootRun --args="--spring.profiles.active=local --spring.datasource.url=jdbc:postgresql://localhost:5433/obpm"

                    # bash / macOS / Linux
                    POSTGRES_PORT=5433 docker compose up -d postgres
                    ./gradlew :platform-app:bootRun --args='--spring.profiles.active=local --spring.datasource.url=jdbc:postgresql://localhost:5433/obpm'
                """.formatted(endpoint.port());
    }

    static String credentialsHint(String username) {
        if (username == null || username.isBlank()) {
            return "";
        }
        return """

                The bundled database uses the role '%s' with the password 'bpm_password'
                (see docker-compose.yml). Set DB_USERNAME / DB_PASSWORD for an existing server.
                """.formatted(username);
    }

    /**
     * Classifies the PostgreSQL SQL states that mean "the server is there but unusable for us".
     */
    static boolean isConnectionProblem(String sqlState, String message) {
        if (sqlState != null && sqlState.length() >= 2) {
            String sqlClass = sqlState.substring(0, 2);
            return switch (sqlClass) {
                // 08xxx - connection exception (refused, unknown host, timeout, ...)
                case "08" -> true;
                // 28xxx - invalid authorization specification
                case "28" -> true;
                // 3D000 - invalid catalog name, i.e. the database does not exist
                case "3D" -> true;
                default -> false;
            };
        }
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("password authentication failed")
                || lower.contains("connection refused")
                || lower.contains("does not exist")
                || lower.contains("the database system is");
    }
}
