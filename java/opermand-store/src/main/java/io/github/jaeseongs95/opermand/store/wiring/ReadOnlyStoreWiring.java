package io.github.jaeseongs95.opermand.store.wiring;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;

import io.github.jaeseongs95.opermand.store.StoreJdbcConfiguration;
import io.github.jaeseongs95.opermand.store.journal.JournalReadOnlyConfiguration;

/**
 * Explicit read-only store wiring for {@code opermand-migrate --dry-run}.
 * Exposes only {@code OperationMetadataLookup} and JDBC UTC/quoting helpers with zero attachment,
 * keyring, migration, or writable store adapters.
 */
@Configuration(proxyBeanMethods = false)
@Import({StoreJdbcConfiguration.class, JournalReadOnlyConfiguration.class})
@EnableJdbcRepositories(basePackages = "io.github.jaeseongs95.opermand.store.journal")
public class ReadOnlyStoreWiring {
}
