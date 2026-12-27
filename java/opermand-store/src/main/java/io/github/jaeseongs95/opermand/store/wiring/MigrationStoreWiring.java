package io.github.jaeseongs95.opermand.store.wiring;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentPrepConfiguration;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorageConfiguration;
import io.github.jaeseongs95.opermand.store.StoreJdbcConfiguration;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentStoreConfiguration;
import io.github.jaeseongs95.opermand.store.journal.JournalStoreConfiguration;

/**
 * Explicit writable journal and encrypted-attachment store wiring for {@code opermand-migrate}.
 * Deliberately excludes {@code MigrationConfiguration}, {@code AttachmentReaper}, and unrelated secret/OAuth adapters.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    StoreJdbcConfiguration.class,
    JournalStoreConfiguration.class,
    AttachmentStoreConfiguration.class,
    PrivateStorageConfiguration.class,
    AttachmentPrepConfiguration.class
})
@EnableJdbcRepositories(basePackages = {
    "io.github.jaeseongs95.opermand.store.journal",
    "io.github.jaeseongs95.opermand.store.attachment"
})
public class MigrationStoreWiring {
}
