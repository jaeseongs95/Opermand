package io.github.jaeseongs95.opermand.app.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.capacity.RuntimeCapacityStore;
import io.github.jaeseongs95.opermand.app.config.CoreAppConfiguration;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.file.UploadAdmission;
import io.github.jaeseongs95.opermand.app.journal.HistoryQuery;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.storage.StorageProtection;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.command.CommandRiskCatalog;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class CommandRiskCatalogLoaderTest {

    // Boot's JsonMapper bean ignores unknown properties (the file has the keys schemaVersion, purpose, authorityEffect and argumentScope); the test mapper is set the same way.
    private final JsonMapper mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Test
    @DisplayName("S2-RE-01: the loader reads the catalog of the domain resource: default commands, the excluded sudo and the known commands")
    void catalogIsRead() {
        CommandRiskCatalog catalog = new CommandRiskCatalogLoader(mapper).catalog();
        assertThat(catalog.defaultCommands()).contains("pwd", "ls", "hostname");
        assertThat(catalog.excludedCommands()).containsExactly("sudo");
        assertThat(catalog.commands()).containsKeys("pwd", "ls", "stat");
    }

    @Test
    @DisplayName("Real CoreAppConfiguration registers CommandRiskCatalogLoader as a @Bean and fails startup on a corrupt catalog")
    void coreAppConfigurationRegistersLoaderAndFailsOnCorruptCatalog(@TempDir Path tempDir) throws Exception {
        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CoreAppCollaboratorsConfig.class, CoreAppConfiguration.class);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CommandRiskCatalogLoader.class);
            assertThat(context.getBean(CommandRiskCatalogLoader.class).catalog().excludedCommands()).containsExactly("sudo");
        });

        Path corruptResource = tempDir.resolve(CommandRiskCatalogLoader.RESOURCE);
        Files.createDirectories(corruptResource.getParent());
        Files.writeString(corruptResource, "{corrupt-json");
        URL corruptUrl = corruptResource.toUri().toURL();
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader corruptLoader = new URLClassLoader(new URL[0], original) {
            @Override
            public URL getResource(String name) {
                return CommandRiskCatalogLoader.RESOURCE.equals(name) ? corruptUrl : super.getResource(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(corruptLoader);
            runner.run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .isInstanceOf(BeanCreationException.class)
                    .hasRootCauseInstanceOf(JacksonException.class);
            });
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CoreAppCollaboratorsConfig {

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        }

        @Bean PlatformTransactionManager txManager() { return Mockito.mock(PlatformTransactionManager.class); }
        @Bean MaintenanceStore maintenanceStore() { return Mockito.mock(MaintenanceStore.class); }
        @Bean StorageProtection storageProtection() { return Mockito.mock(StorageProtection.class); }
        @Bean ArtifactRegistry artifactRegistry() { return Mockito.mock(ArtifactRegistry.class); }
        @Bean ArtifactPayloadStore artifactPayloadStore() { return Mockito.mock(ArtifactPayloadStore.class); }
        @Bean AttachmentStore attachmentStore() { return Mockito.mock(AttachmentStore.class); }
        @Bean OutputManifestStore outputManifestStore() { return Mockito.mock(OutputManifestStore.class); }
        @Bean OutputPayloadStore outputPayloadStore() { return Mockito.mock(OutputPayloadStore.class); }
        @Bean TargetPlatformRegistry targetPlatformRegistry() { return Mockito.mock(TargetPlatformRegistry.class); }
        @Bean RemoteFileTransfer remoteFileTransfer() { return Mockito.mock(RemoteFileTransfer.class); }
        @Bean TransferLimits transferLimits() { return Mockito.mock(TransferLimits.class); }
        @Bean StagingTimes stagingTimes() { return StagingTimes.defaults(); }
        @Bean UploadAdmission uploadAdmission() { return Mockito.mock(UploadAdmission.class); }
        @Bean OperationJournal operationJournal() { return Mockito.mock(OperationJournal.class); }
        @Bean RuntimeCapacityStore runtimeCapacityStore() { return Mockito.mock(RuntimeCapacityStore.class); }
        @Bean ConfiguredTargets configuredTargets() { return Mockito.mock(ConfiguredTargets.class); }
        @Bean DesktopLeaseStore desktopLeaseStore() { return Mockito.mock(DesktopLeaseStore.class); }
        @Bean DeviceTokenStore deviceTokenStore() { return Mockito.mock(DeviceTokenStore.class); }
        @Bean AuditLog auditLog() { return Mockito.mock(AuditLog.class); }
        @Bean HistoryQuery historyQuery() { return Mockito.mock(HistoryQuery.class); }
        @Bean TargetSource targetSource() { return Mockito.mock(TargetSource.class); }
        @Bean CommandPolicyStore commandPolicyStore() { return Mockito.mock(CommandPolicyStore.class); }
    }
}
