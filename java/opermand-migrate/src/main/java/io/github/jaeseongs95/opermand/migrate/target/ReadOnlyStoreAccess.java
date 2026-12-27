package io.github.jaeseongs95.opermand.migrate.target;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;
import io.github.jaeseongs95.opermand.store.wiring.ReadOnlyStoreWiring;

/**
 * Metadata-only store access for {@code --dry-run}: loads only {@link OperationMetadataLookup} and the UTC/quoting JDBC helpers so a dry run checks collisions and the
 * unknown budget against the {@code operation} table without creating, opening, or reading the attachment keyring or any encrypted body files.
 */
@Configuration(proxyBeanMethods = false)
@Import(ReadOnlyStoreWiring.class)
class ReadOnlyStoreAccess {

    @Bean
    ExistingHistory existingHistory(OperationMetadataLookup lookup) {
        return new StoredHistory(lookup);
    }
}
