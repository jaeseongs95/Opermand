package io.github.jaeseongs95.opermand.store.capacity;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.jdbc.core.JdbcOperations;

/** Explicit bean registrations for runtime capacity storage adapters. */
@Configuration(proxyBeanMethods = false)
public class CapacityStoreConfiguration {

    @Bean
    CapacityMapper capacityMapper() {
        return new CapacityMapper();
    }

    @Bean
    public JdbcRuntimeCapacityStore jdbcRuntimeCapacityStore(
        RuntimeCapacityRowRepository capacities,
        RuntimeCapacityTargetRowRepository targets,
        JdbcAggregateOperations aggregates,
        CapacityMapper mapper,
        JdbcOperations jdbcOperations
    ) {
        return new JdbcRuntimeCapacityStore(capacities, targets, aggregates, mapper, jdbcOperations);
    }
}
