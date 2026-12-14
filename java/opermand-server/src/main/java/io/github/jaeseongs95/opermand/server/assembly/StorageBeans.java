package io.github.jaeseongs95.opermand.server.assembly;

import java.nio.file.Path;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyLocation;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;

/**
 * The value beans that opermand-store and opermand-app ask for and cannot make themselves: {@link StorageRoots}, {@link AttachmentKeyLocation}, {@link ArtifactLimits},
 * {@link TransferLimits}, and {@link StagingTimes}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PortalStorageProperties.class)
public class StorageBeans {

    private final StorageSettings settings;

    public StorageBeans(StorageSettings settings) {
        this.settings = settings;
    }

    @Bean
    public StorageRoots storageRoots() {
        return new StorageRoots(settings.artifactsFolder(), settings.outputsFolder(), settings.attachmentsFolder(), settings.keyringFolder());
    }

    @Bean
    public AttachmentKeyLocation attachmentKeyLocation(StorageRoots roots, PortalStorageProperties properties) {
        Path chosen;
        if (properties.keyFile() != null) {
            chosen = properties.keyFile();
        } else if (settings.keyFile() != null) {
            chosen = settings.keyFile();
        } else {
            chosen = roots.keyring().resolve(AttachmentKeyring.DEFAULT_FILE_NAME);
        }
        return new AttachmentKeyLocation(chosen);
    }

    @Bean
    public ArtifactLimits artifactLimits() {
        return settings.artifactLimits();
    }

    @Bean
    public TransferLimits transferLimits() {
        return new TransferLimits(TransferLimits.DEFAULT_DEADLINE, DataSize.ofBytes(settings.artifactLimits().maxFileBytes()));
    }

    @Bean
    public StagingTimes stagingTimes() {
        return settings.stagingTimes();
    }
}
