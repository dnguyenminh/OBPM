package com.platform.bpm.app.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Reads the <em>optional</em> variables of a task-completion request.
 *
 * <p>{@code @RequestBody(required = false)} is not enough for that: Spring still rejects the
 * request with {@code 415 Unsupported Media Type} whenever the client announces a media type that
 * has no matching message converter - most notably {@code application/x-www-form-urlencoded}, which
 * is the default of {@code Invoke-RestMethod}, of {@code curl -d} without an explicit header and of
 * plain HTML forms. The body is therefore read straight from the servlet stream and interpreted
 * leniently:
 * <ul>
 *   <li>no body at all -> no variables (the common "just complete the task" call)</li>
 *   <li>{@code application/json} -> a JSON object</li>
 *   <li>{@code application/x-www-form-urlencoded} -> flat {@code key=value} pairs</li>
 * </ul>
 *
 * <p>A malformed JSON payload is rejected with {@link IllegalArgumentException}, which the
 * {@code GlobalExceptionHandler} turns into a {@code 400 Bad Request}.
 */
@Component
public class TaskVariablesParser {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    public TaskVariablesParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> parse(HttpServletRequest request) throws IOException {
        byte[] raw = request.getInputStream().readAllBytes();
        if (raw.length == 0) {
            return Map.of();
        }
        String text = new String(raw, charsetOf(request));
        if (text.isBlank()) {
            return Map.of();
        }
        if (isFormUrlEncoded(request.getContentType())) {
            return parseFormEncoded(text);
        }
        try {
            return objectMapper.readValue(text, MAP_TYPE);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                    "Task variables must be a JSON object: " + e.getOriginalMessage());
        }
    }

    private static boolean isFormUrlEncoded(String contentType) {
        return contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE);
    }

    private static Map<String, Object> parseFormEncoded(String text) {
        Map<String, Object> variables = new LinkedHashMap<>();
        for (String pair : text.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String key = separator < 0 ? pair : pair.substring(0, separator);
            String value = separator < 0 ? "" : pair.substring(separator + 1);
            variables.put(decode(key), decode(value));
        }
        return variables;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static Charset charsetOf(HttpServletRequest request) {
        String encoding = request.getCharacterEncoding();
        if (encoding == null || encoding.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(encoding);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }
}
