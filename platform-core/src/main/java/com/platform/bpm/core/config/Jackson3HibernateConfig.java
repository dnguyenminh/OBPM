package com.platform.bpm.core.config;

import org.hibernate.cfg.AvailableSettings;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Registers a Jackson 3 ({@code tools.jackson.databind.ObjectMapper}) {@link FormatMapper}
 * with Hibernate 7 so {@code @JdbcTypeCode(SqlTypes.JSON)} columns map cleanly to/from
 * PostgreSQL {@code JSONB} using Jackson 3 {@link JsonNode} and Records.
 */
@Configuration
public class Jackson3HibernateConfig {

    @Bean
    public HibernatePropertiesCustomizer jackson3JsonFormatMapperCustomizer(ObjectMapper objectMapper) {
        return hibernateProperties ->
                hibernateProperties.put(AvailableSettings.JSON_FORMAT_MAPPER, new Jackson3JsonFormatMapper(objectMapper));
    }

    static final class Jackson3JsonFormatMapper implements FormatMapper {

        private final ObjectMapper objectMapper;

        Jackson3JsonFormatMapper(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T fromString(CharSequence charSequence, JavaType<T> javaType, WrapperOptions wrapperOptions) {
            if (charSequence == null) {
                return null;
            }
            String json = charSequence.toString();
            if (JsonNode.class.isAssignableFrom(javaType.getJavaTypeClass())) {
                return (T) objectMapper.readTree(json);
            }
            return objectMapper.readValue(json, objectMapper.constructType(javaType.getJavaType()));
        }

        @Override
        public <T> String toString(T value, JavaType<T> javaType, WrapperOptions wrapperOptions) {
            if (value == null) {
                return null;
            }
            return objectMapper.writeValueAsString(value);
        }
    }
}
