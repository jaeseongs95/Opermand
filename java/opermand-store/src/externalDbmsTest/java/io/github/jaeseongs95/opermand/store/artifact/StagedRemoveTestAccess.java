package io.github.jaeseongs95.opermand.store.artifact;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;

/** Minimal wiring exposing {@link JdbcStagedRemoveStore} to {@code externalDbmsTest} without unrelated app beans. */
@Configuration(proxyBeanMethods = false)
public class StagedRemoveTestAccess {

    @Bean
    StagedRemoveStore stagedRemoveStore(StagedRemoveRowRepository rows) {
        return new JdbcStagedRemoveStore(rows);
    }
}
