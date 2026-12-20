package io.github.jaeseongs95.opermand.store.storage;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.store.StorageRoots;

/** Explicit bean registration for {@link PrivateStorageProtection}. */
@Configuration(proxyBeanMethods = false)
public class StorageStoreConfiguration {

    @Bean
    public PrivateStorageProtection privateStorageProtection(StorageRoots roots, PrivateStorages storages) {
        return new PrivateStorageProtection(roots, storages);
    }
}
