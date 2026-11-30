package com.platform.bpm.core.dispatch;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Default secret resolver supporting:
 * <ul>
 *   <li>{@code env:VAR_NAME} — reads from environment variable / Spring properties</li>
 *   <li>{@code b64:<base64>} — decodes Base64-encoded secret</li>
 *   <li>{@code vault:<path>} — delegates to Spring property override {@code platform.secrets.<path>} (Vault Agent/CSI mount)</li>
 *   <li>{@code plain:<value>} or raw fallback for local development</li>
 * </ul>
 */
@Component
public class DefaultSecretResolver implements SecretResolverPort {

    private final Environment environment;

    public DefaultSecretResolver(Environment environment) {
        this.environment = environment;
    }

    @Override
    public String resolve(String secretRefOrEncrypted) {
        if (secretRefOrEncrypted == null || secretRefOrEncrypted.isBlank()) {
            throw new IllegalArgumentException("Secret reference must not be blank");
        }
        if (secretRefOrEncrypted.startsWith("env:")) {
            String key = secretRefOrEncrypted.substring(4);
            String value = environment.getProperty(key);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("Missing environment secret: " + key);
            }
            return value;
        }
        if (secretRefOrEncrypted.startsWith("vault:")) {
            String path = secretRefOrEncrypted.substring(6).replace('/', '.');
            String value = environment.getProperty("platform.secrets." + path);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("Missing Vault secret mapping for: " + secretRefOrEncrypted);
            }
            return value;
        }
        if (secretRefOrEncrypted.startsWith("b64:")) {
            byte[] decoded = Base64.getDecoder().decode(secretRefOrEncrypted.substring(4));
            return new String(decoded, StandardCharsets.UTF_8);
        }
        if (secretRefOrEncrypted.startsWith("plain:")) {
            return secretRefOrEncrypted.substring(6);
        }
        return secretRefOrEncrypted;
    }
}
