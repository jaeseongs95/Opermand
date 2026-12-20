package io.github.jaeseongs95.opermand.app.storage;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Explicit bean registrations for owner-only private storage rules and selector.
 * Registers POSIX before ACL explicitly so ordering does not rely on component scanning or {@code @Order}.
 */
@Configuration(proxyBeanMethods = false)
public class PrivateStorageConfiguration {

    @Bean
    public PosixPrivateStorage posixPrivateStorage() {
        return new PosixPrivateStorage();
    }

    @Bean
    public AclPrivateStorage aclPrivateStorage() {
        return new AclPrivateStorage();
    }

    @Bean
    public PrivateStorages privateStorages(PosixPrivateStorage posix, AclPrivateStorage acl) {
        return new PrivateStorages(List.of(posix, acl));
    }
}
