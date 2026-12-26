package io.github.jaeseongs95.opermand.migrate.target;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.domain.attachment.AttachmentIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;
import io.github.jaeseongs95.opermand.store.wiring.MigrationStoreWiring;

/**
 * The full journal and encrypted-attachment store wiring used by a real migration run (and full store inspection in tests): imports {@link MigrationStoreWiring}
 * explicitly while keeping {@code opermand-migrate}'s compiled classes free of direct {@code opermand-app} references (rule A-DIR).
 */
@Configuration(proxyBeanMethods = false)
@Import(MigrationStoreWiring.class)
class StoreAccess {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SecureRandom secureRandom() {
        return new SecureRandom();
    }

    @Bean
    Digester digester() {
        return new Sha256Digester();
    }

    @Bean
    OperationIdGenerator operationIdGenerator(SecureRandom random) {
        return new OperationIdGenerator(random);
    }

    @Bean
    AttachmentIdGenerator attachmentIdGenerator(SecureRandom random) {
        return new AttachmentIdGenerator(random);
    }

    @Bean
    StorageRoots storageRoots(ObjectProvider<MigrationTarget> targetProvider) {
        Path base = targetProvider.getObject().dataDir();
        return new StorageRoots(base.resolve("artifacts"), base.resolve("outputs"), base.resolve("attachments"), base.resolve("keyring"));
    }

    @Bean
    ExistingHistory existingHistory(OperationMetadataLookup lookup) {
        return new StoredHistory(lookup);
    }
}
