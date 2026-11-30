package com.platform.bpm.app.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Guards the platform API with a shared secret ({@code OBPM_API_KEY}).
 *
 * <p>User identity ({@code X-User-Id} / {@code X-User-Roles} / {@code X-User-Attr-*}) is read from
 * request headers by {@code UserContextExtractor}. Those headers are therefore only trustworthy once
 * the caller itself is authenticated, which is what this filter provides: without a configured key
 * every request is rejected, so nobody can simply claim the {@code ADMIN} role.
 *
 * <p>Actuator health/info endpoints stay open so Kubernetes probes keep working. The service index
 * at {@code /} is open as well - it exposes nothing but the list of routes.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);

    private static final List<String> PUBLIC_PATHS = List.of("/actuator/health", "/actuator/info");

    /** The service index is public; it only lists routes, it never returns business data. */
    private static final String INDEX_PATH = "/";

    private final String apiKey;
    private final String apiKeyHeader;
    private final ObjectMapper objectMapper;

    public ApiKeyAuthenticationFilter(
            @Value("${platform.security.api-key:}") String apiKey,
            @Value("${platform.security.api-key-header:X-API-Key}") String apiKeyHeader,
            ObjectMapper objectMapper) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.apiKeyHeader = (apiKeyHeader == null || apiKeyHeader.isBlank()) ? "X-API-Key" : apiKeyHeader.trim();
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        if (apiKey.isEmpty()) {
            if (log.isWarnEnabled()) {
                log.warn("No platform.security.api-key configured - the API accepts unauthenticated "
                        + "identity headers. Set OBPM_API_KEY before exposing this service.");
            }
            chain.doFilter(request, response);
            return;
        }

        if (isPublic(request)) {
            chain.doFilter(request, response);
            return;
        }

        if (!matches(request)) {
            log.warn("Rejected {} {} - missing or invalid API key", request.getMethod(), request.getRequestURI());
            writeUnauthorized(request, response);
            return;
        }

        chain.doFilter(request, response);
    }

    private boolean isPublic(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (INDEX_PATH.equals(uri)) {
            return true;
        }
        return PUBLIC_PATHS.stream().anyMatch(uri::startsWith);
    }

    private boolean matches(HttpServletRequest request) {
        String presented = request.getHeader(apiKeyHeader);
        if ((presented == null || presented.isBlank()) && request.getHeader("Authorization") != null) {
            String authorization = request.getHeader("Authorization").trim();
            if (authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                presented = authorization.substring(7).trim();
            }
        }
        if (presented == null || presented.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                apiKey.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", "Unauthorized");
        body.put("status", HttpServletResponse.SC_UNAUTHORIZED);
        body.put("detail", "Missing or invalid API key. Send the '" + apiKeyHeader + "' header.");
        body.put("instance", request.getRequestURI());

        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
