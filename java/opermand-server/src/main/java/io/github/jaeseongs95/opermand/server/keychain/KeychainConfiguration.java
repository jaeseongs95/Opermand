package io.github.jaeseongs95.opermand.server.keychain;

import java.nio.file.FileSystems;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;

/**
 * Registers the host's native zero-dependency {@link KeychainCredentialProvider} detected via runtime
 * capabilities ({@code Advapi32.dll} on Windows; {@code posix} view + {@code secret-tool} on Linux).
 */
@Configuration(proxyBeanMethods = false)
public class KeychainConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public KeychainCredentialProvider keychainCredentialProvider(Environment environment) {
        WindowsCredReadKeychain windows = WindowsCredReadKeychain.tryCreate();
        if (windows != null) {
            return windows;
        }
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return new LinuxSecretToolKeychain(environment);
        }
        return KeychainCredentialProvider.UNAVAILABLE;
    }
}
