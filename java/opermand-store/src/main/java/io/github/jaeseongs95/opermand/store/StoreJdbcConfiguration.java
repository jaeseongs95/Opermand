package io.github.jaeseongs95.opermand.store;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Core JDBC configuration shared by the full portal store, the read-only migration dry-run store,
 * and the writable migration store without widening package-private helper visibility.
 */
@Configuration(proxyBeanMethods = false)
@Import(UtcJdbcConversions.class)
public class StoreJdbcConfiguration {

    @Bean
    public static BeanPostProcessor identifierQuoting() {
        return new IdentifierQuoting();
    }

    @Bean
    public UtcTimestamps utcTimestamps() {
        return new UtcTimestamps();
    }
}
