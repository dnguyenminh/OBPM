package com.platform.bpm.app.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The task-completion endpoint accepts an optional variable payload. Clients differ wildly in the
 * {@code Content-Type} they send (JSON, form-urlencoded, none at all), and Spring's
 * {@code @RequestBody(required = false)} would answer 415 for everything but JSON. The parser
 * therefore has to cope with all of them.
 */
class TaskVariablesParserTest {

    private final TaskVariablesParser parser =
            new TaskVariablesParser(JsonMapper.builder().build());

    private MockHttpServletRequest request(String contentType, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/worklist/tasks/t1/complete");
        if (contentType != null) {
            request.setContentType(contentType);
        }
        if (body != null) {
            request.setContent(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return request;
    }

    @Test
    void shouldReturnNoVariablesForAnEmptyBody() throws Exception {
        assertThat(parser.parse(request("application/json", null))).isEmpty();
        assertThat(parser.parse(request("application/x-www-form-urlencoded", null))).isEmpty();
        assertThat(parser.parse(request(null, null))).isEmpty();
    }

    @Test
    void shouldParseJsonVariables() throws Exception {
        Map<String, Object> variables =
                parser.parse(request("application/json", "{\"decision\":\"APPROVED\",\"score\":42}"));

        assertThat(variables).containsEntry("decision", "APPROVED").containsEntry("score", 42);
    }

    @Test
    void shouldParseFormUrlEncodedVariables() throws Exception {
        Map<String, Object> variables =
                parser.parse(request("application/x-www-form-urlencoded", "decision=APPROVED&note=ok"));

        assertThat(variables).containsEntry("decision", "APPROVED").containsEntry("note", "ok");
    }

    @Test
    void shouldRejectMalformedJson() {
        assertThatThrownBy(() -> parser.parse(request("application/json", "{not-json")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be a JSON object");
    }
}
