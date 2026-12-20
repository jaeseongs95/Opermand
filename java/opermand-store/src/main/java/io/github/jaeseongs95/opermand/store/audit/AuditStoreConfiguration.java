package io.github.jaeseongs95.opermand.store.audit;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/** Explicit bean registrations for audit storage adapters. */
@Configuration(proxyBeanMethods = false)
public class AuditStoreConfiguration {

    @Bean
    public JdbcAuditLog jdbcAuditLog(JdbcClient jdbc, Clock clock, UtcTimestamps timestamps) {
        return new JdbcAuditLog(jdbc, clock, timestamps);
    }

    @Bean
    public JdbcRefusalStreakLog jdbcRefusalStreakLog(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcRefusalStreakLog(jdbc, jdbcOperations, timestamps);
    }
}
