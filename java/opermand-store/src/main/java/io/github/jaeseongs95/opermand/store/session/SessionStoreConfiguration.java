package io.github.jaeseongs95.opermand.store.session;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/** Explicit bean registrations for admin persistent session storage adapters. */
@Configuration(proxyBeanMethods = false)
public class SessionStoreConfiguration {

    @Bean
    public JdbcAdminSessionStore jdbcAdminSessionStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcAdminSessionStore(jdbc, jdbcOperations, timestamps);
    }
}
