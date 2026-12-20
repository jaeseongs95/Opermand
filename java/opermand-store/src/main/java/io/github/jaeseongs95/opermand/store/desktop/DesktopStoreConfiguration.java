package io.github.jaeseongs95.opermand.store.desktop;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

/** Explicit bean registrations for remote desktop lease storage adapters. */
@Configuration(proxyBeanMethods = false)
public class DesktopStoreConfiguration {

    @Bean
    public JdbcDesktopLeaseStore jdbcDesktopLeaseStore(DesktopLeaseRowRepository rows, JdbcAggregateOperations aggregates) {
        return new JdbcDesktopLeaseStore(rows, aggregates);
    }
}
