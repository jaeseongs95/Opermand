package io.github.jaeseongs95.opermand.store.target;

import java.security.SecureRandom;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;

/** Explicit bean registrations for managed target and target secret storage adapters. */
@Configuration(proxyBeanMethods = false)
public class TargetStoreConfiguration {

    @Bean
    public FileTargetSecretStore fileTargetSecretStore(
        StorageRoots roots,
        AttachmentKeyring keyring,
        PrivateStorages storages,
        SecureRandom random
    ) {
        return new FileTargetSecretStore(roots, keyring, storages, random);
    }

    @Bean
    public JdbcActiveTargetWorkCheck jdbcActiveTargetWorkCheck(JdbcClient jdbc, ObjectProvider<DesktopLeaseStore> desktopLeases) {
        return new JdbcActiveTargetWorkCheck(jdbc, desktopLeases);
    }

    @Bean
    public JdbcManagedTargetStore jdbcManagedTargetStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcManagedTargetStore(jdbc, jdbcOperations, timestamps);
    }
}
