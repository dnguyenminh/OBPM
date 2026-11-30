package com.platform.bpm.app.diagnostics;

import java.net.URI;

/**
 * The host/port/database a JDBC URL points to.
 *
 * <p>Only {@code jdbc:postgresql://host[:port]/db} is understood; anything else (multi-host URLs,
 * non-PostgreSQL drivers) yields {@code null} and is skipped by the diagnostics.
 */
record PostgresEndpoint(String host, int port, String database, String jdbcUrl) {

    static PostgresEndpoint fromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql://")) {
            return null;
        }
        String remainder = jdbcUrl.substring("jdbc:postgresql://".length());
        String authority = remainder;
        String database = "";
        int slash = remainder.indexOf('/');
        if (slash >= 0) {
            authority = remainder.substring(0, slash);
            database = remainder.substring(slash + 1);
            int query = database.indexOf('?');
            if (query >= 0) {
                database = database.substring(0, query);
            }
        }
        int query = authority.indexOf('?');
        if (query >= 0) {
            authority = authority.substring(0, query);
        }
        if (authority.isBlank() || authority.contains(",")) {
            // Multi-host URLs (failover) are not checked - the driver picks one of them.
            return null;
        }
        String host = authority;
        int port = 5432;
        int colon = authority.lastIndexOf(':');
        if (colon > 0) {
            host = authority.substring(0, colon);
            try {
                port = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        try {
            // Normalise IPv6 literals such as [::1]:5432.
            URI uri = URI.create("postgresql://" + authority);
            if (uri.getHost() != null) {
                host = uri.getHost();
            }
        } catch (RuntimeException e) {
            // Keep the raw authority - the TCP check will report the real problem.
        }
        return new PostgresEndpoint(host, port, database, jdbcUrl);
    }

    boolean isDefaultPort() {
        return port == 5432;
    }
}
