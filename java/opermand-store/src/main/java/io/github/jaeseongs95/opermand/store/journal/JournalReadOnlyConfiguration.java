package io.github.jaeseongs95.opermand.store.journal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Read-only journal metadata configuration for {@code --dry-run}. Exposes only {@link OperationMetadataLookup}
 * so dry runs never touch encrypted attachment stores or keyrings.
 */
@Configuration(proxyBeanMethods = false)
public class JournalReadOnlyConfiguration {

    @Bean
    public OperationMetadataLookup operationMetadataLookup(OperationRowRepository operations) {
        return new OperationMetadataLookup(operations);
    }
}
