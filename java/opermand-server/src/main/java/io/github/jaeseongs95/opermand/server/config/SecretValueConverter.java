package io.github.jaeseongs95.opermand.server.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Spring Boot property converter binding secret configuration strings into {@link SecretValue} so values never leak through {@code toString()} or logs.
 */
@Component
@ConfigurationPropertiesBinding
public class SecretValueConverter implements Converter<String, SecretValue> {

    @Override
    public @Nullable SecretValue convert(@Nullable String source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        return SecretValue.of(source);
    }
}
