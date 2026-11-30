package com.platform.bpm.app.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Service index served at {@code /}.
 *
 * <p>OBPM is a headless platform: there is no web UI, so requesting the root used to answer with
 * Spring's generic "Whitelabel Error Page" / 404. This controller replaces that with a short,
 * machine readable description of the API - useful for humans who just opened the browser and for
 * scripts that want to discover the available routes.
 *
 * <p>The endpoint is public (see {@code ApiKeyAuthenticationFilter}): it lists routes only, it
 * never returns business data.
 */
@RestController
public class ServiceIndexController {

    private final String apiKeyHeader;
    private final boolean apiKeyConfigured;

    public ServiceIndexController(
            @Value("${platform.security.api-key:}") String apiKey,
            @Value("${platform.security.api-key-header:X-API-Key}") String apiKeyHeader) {
        this.apiKeyConfigured = apiKey != null && !apiKey.isBlank();
        this.apiKeyHeader = (apiKeyHeader == null || apiKeyHeader.isBlank()) ? "X-API-Key" : apiKeyHeader.trim();
    }

    @GetMapping("/")
    public Map<String, Object> index() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "obpm-platform");
        body.put("description", "Object-Oriented BPM Platform on Flowable OSS - headless REST API, no web UI.");
        body.put("authentication", Map.of(
                "required", apiKeyConfigured,
                "header", apiKeyHeader,
                "note", apiKeyConfigured
                        ? "Send the shared secret in the header above (or 'Authorization: Bearer <key>')."
                        : "No API key configured - the API accepts unauthenticated identity headers (development only)."));
        body.put("identityHeaders", List.of("X-User-Id", "X-User-Roles", "X-User-Attr-<name>"));
        body.put("endpoints", Map.of(
                "objects", List.of(
                        "POST   /api/v1/objects",
                        "GET    /api/v1/objects/{id}",
                        "PATCH  /api/v1/objects/{id}",
                        "POST   /api/v1/objects/{id}/suspend",
                        "POST   /api/v1/objects/{id}/resume",
                        "POST   /api/v1/objects/{id}/terminate",
                        "POST   /api/v1/objects/{id}/migrate",
                        "POST   /api/v1/objects/migrate/batch",
                        "GET    /api/v1/objects/{id}/audit",
                        "POST   /api/v1/objects/{id}/relations",
                        "GET    /api/v1/objects/{id}/relations",
                        "POST   /api/v1/objects/{id}/documents",
                        "GET    /api/v1/objects/{id}/documents",
                        "GET    /api/v1/objects/documents/{docId}/download"),
                "worklist", List.of(
                        "GET    /api/v1/worklist/{className}",
                        "POST   /api/v1/worklist/{className}/next",
                        "GET    /api/v1/worklist/{className}/filters",
                        "POST   /api/v1/worklist/filters",
                        "DELETE /api/v1/worklist/filters/{filterId}",
                        "POST   /api/v1/worklist/tasks/{taskId}/claim",
                        "POST   /api/v1/worklist/tasks/{taskId}/release",
                        "POST   /api/v1/worklist/tasks/{taskId}/reassign",
                        "POST   /api/v1/worklist/tasks/{taskId}/complete"),
                "metadata", List.of(
                        "POST   /api/v1/metadata/classes",
                        "GET    /api/v1/metadata/classes/{className}/{version}/merged",
                        "POST   /api/v1/metadata/classes/{className}/{version}/validate"),
                "webhooks", List.of(
                        "POST   /api/v1/webhooks/subscriptions",
                        "GET    /api/v1/webhooks/dead",
                        "POST   /api/v1/webhooks/dead/{dispatchId}/replay"),
                "operations", List.of(
                        "GET    /actuator/health",
                        "GET    /actuator/health/readiness",
                        "GET    /actuator/health/liveness",
                        "GET    /actuator/info")));
        body.put("documentation", "https://github.com/dnguyenminh/OBPM#readme");
        return body;
    }
}
