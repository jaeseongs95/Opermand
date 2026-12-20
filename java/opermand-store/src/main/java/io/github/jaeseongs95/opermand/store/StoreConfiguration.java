package io.github.jaeseongs95.opermand.store;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;

import io.github.jaeseongs95.opermand.store.artifact.ArtifactStoreConfiguration;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentStoreConfiguration;
import io.github.jaeseongs95.opermand.store.audit.AuditStoreConfiguration;
import io.github.jaeseongs95.opermand.store.capacity.CapacityStoreConfiguration;
import io.github.jaeseongs95.opermand.store.desktop.DesktopStoreConfiguration;
import io.github.jaeseongs95.opermand.store.device.DeviceStoreConfiguration;
import io.github.jaeseongs95.opermand.store.journal.JournalStoreConfiguration;
import io.github.jaeseongs95.opermand.store.maintenance.MaintenanceStoreConfiguration;
import io.github.jaeseongs95.opermand.store.migration.MigrationConfiguration;
import io.github.jaeseongs95.opermand.store.oauth.OAuthStoreConfiguration;
import io.github.jaeseongs95.opermand.store.output.OutputStoreConfiguration;
import io.github.jaeseongs95.opermand.store.policy.PolicyStoreConfiguration;
import io.github.jaeseongs95.opermand.store.session.SessionStoreConfiguration;
import io.github.jaeseongs95.opermand.store.sql.SqlStoreConfiguration;
import io.github.jaeseongs95.opermand.store.storage.StorageStoreConfiguration;
import io.github.jaeseongs95.opermand.store.target.TargetStoreConfiguration;

/**
 * Turns the storage adapter on: the Spring Data JDBC repositories under {@code ...opermand.store} and all explicit package-local
 * storage configuration classes. The application that assembles the product imports this class; Boot's own repository auto-configuration looks at
 * the package of the application class only, and that package is not this one, which is why the repositories are enabled here by name.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    StoreJdbcConfiguration.class,
    ArtifactStoreConfiguration.class,
    AttachmentStoreConfiguration.class,
    AuditStoreConfiguration.class,
    CapacityStoreConfiguration.class,
    DesktopStoreConfiguration.class,
    DeviceStoreConfiguration.class,
    JournalStoreConfiguration.class,
    MaintenanceStoreConfiguration.class,
    MigrationConfiguration.class,
    OAuthStoreConfiguration.class,
    OutputStoreConfiguration.class,
    PolicyStoreConfiguration.class,
    SessionStoreConfiguration.class,
    SqlStoreConfiguration.class,
    StorageStoreConfiguration.class,
    TargetStoreConfiguration.class
})
@EnableJdbcRepositories
public class StoreConfiguration {
}
