package com.platform.bpm.core.security;

import java.util.Map;
import java.util.Set;

public record UserContext(
        String userId,
        Set<String> roles,
        Map<String, Object> attributes
) {
    public UserContext {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        roles = roles != null ? Set.copyOf(roles) : Set.of();
        attributes = attributes != null ? Map.copyOf(attributes) : Map.of();
    }

    public Object attribute(String name) {
        return attributes.get(name);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}
