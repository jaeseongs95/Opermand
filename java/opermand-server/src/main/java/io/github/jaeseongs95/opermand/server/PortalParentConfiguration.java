package io.github.jaeseongs95.opermand.server;

import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jdbc.autoconfigure.DataJdbcRepositoriesAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.app.i18n.MessagesConfiguration;
import io.github.jaeseongs95.opermand.server.assembly.SettingsAssembly;
import io.github.jaeseongs95.opermand.server.config.EnvironmentEditorConfiguration;
import io.github.jaeseongs95.opermand.server.health.AdmissionHealthIndicator;
import io.github.jaeseongs95.opermand.server.health.StorageHealthIndicator;

/**
 * Non-web parent context holding all shared domain, app, store, SSH, desktop, and health-indicator beans
 *. Uses explicit {@link ImportAutoConfiguration} with zero web, security,
 * MCP, or Actuator endpoint auto-configurations.
 */
@Configuration(proxyBeanMethods = false)
@ImportAutoConfiguration({
    DataSourceAutoConfiguration.class,
    DataSourceTransactionManagerAutoConfiguration.class,
    TransactionAutoConfiguration.class,
    JdbcTemplateAutoConfiguration.class,
    JdbcClientAutoConfiguration.class,
    DataJdbcRepositoriesAutoConfiguration.class,
    JacksonAutoConfiguration.class,
    ValidationAutoConfiguration.class
})
@Import({
    SettingsAssembly.class,
    MessagesConfiguration.class,
    EnvironmentEditorConfiguration.class,
    StorageHealthIndicator.class,
    AdmissionHealthIndicator.class,
    DesktopWebBridgeConfiguration.class
})
public class PortalParentConfiguration {
}
