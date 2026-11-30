package com.platform.bpm.app.web;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceIndexControllerTest {

    @Test
    void shouldDescribeTheServiceAndItsRoutes() {
        ServiceIndexController controller = new ServiceIndexController("", "X-API-Key");

        Map<String, Object> index = controller.index();

        assertThat(index.get("service")).isEqualTo("obpm-platform");
        assertThat(index.get("description")).asString().contains("no web UI");

        @SuppressWarnings("unchecked")
        Map<String, Object> auth = (Map<String, Object>) index.get("authentication");
        assertThat(auth.get("required")).isEqualTo(false);
        assertThat(auth.get("header")).isEqualTo("X-API-Key");
    }

    @Test
    void shouldReportThatAnApiKeyIsRequiredWhenOneIsConfigured() {
        ServiceIndexController controller = new ServiceIndexController("s3cret-key", "X-API-Key");

        @SuppressWarnings("unchecked")
        Map<String, Object> auth = (Map<String, Object>) controller.index().get("authentication");

        assertThat(auth.get("required")).isEqualTo(true);
        assertThat(auth.get("note")).asString().contains("shared secret");
    }

    @Test
    void shouldListTheMainEndpointGroups() {
        ServiceIndexController controller = new ServiceIndexController("", "X-API-Key");

        @SuppressWarnings("unchecked")
        Map<String, List<String>> endpoints = (Map<String, List<String>>) controller.index().get("endpoints");

        assertThat(endpoints).containsKeys("objects", "worklist", "metadata", "webhooks", "operations");
        assertThat(endpoints.get("worklist"))
                .anyMatch(route -> route.contains("/api/v1/worklist/{className}"))
                .anyMatch(route -> route.contains("/api/v1/worklist/tasks/{taskId}/complete"));
        assertThat(endpoints.get("operations")).anyMatch(route -> route.contains("/actuator/health"));
    }
}
