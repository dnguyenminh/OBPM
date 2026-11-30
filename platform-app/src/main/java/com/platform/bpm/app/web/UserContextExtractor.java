package com.platform.bpm.app.web;

import com.platform.bpm.core.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Extracts {@link UserContext} from authenticated HTTP request headers (or API Gateway JWT claims forwarded as headers).
 */
@Component
public class UserContextExtractor {

    private static final String ATTR_PREFIX = "X-User-Attr-";

    public UserContext extract(HttpServletRequest request) {
        String userId = headerOrDefault(request, "X-User-Id", "anonymous");
        String rawRoles = headerOrDefault(request, "X-User-Roles", "USER");
        Set<String> roles = Arrays.stream(rawRoles.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());

        Map<String, Object> attrs = new LinkedHashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String name = headerNames.nextElement();
                if (name.regionMatches(true, 0, ATTR_PREFIX, 0, ATTR_PREFIX.length())) {
                    String key = name.substring(ATTR_PREFIX.length());
                    attrs.put(key, request.getHeader(name));
                }
            }
        }
        return new UserContext(userId, roles, attrs);
    }

    private String headerOrDefault(HttpServletRequest request, String name, String fallback) {
        String val = request.getHeader(name);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }
}
