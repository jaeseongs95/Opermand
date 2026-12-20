package io.github.jaeseongs95.opermand.store.maintenance;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

/** Explicit bean registrations for maintenance reservation storage adapters. */
@Configuration(proxyBeanMethods = false)
public class MaintenanceStoreConfiguration {

    @Bean
    public JdbcMaintenanceStore jdbcMaintenanceStore(MaintenanceReservationRowRepository reservations, JdbcAggregateOperations aggregates) {
        return new JdbcMaintenanceStore(reservations, aggregates);
    }
}
