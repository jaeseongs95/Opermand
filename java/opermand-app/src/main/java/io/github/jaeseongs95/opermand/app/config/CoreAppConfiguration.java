package io.github.jaeseongs95.opermand.app.config;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.function.IntSupplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.PlatformTransactionManager;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactImporter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPinning;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReaper;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentPrepConfiguration;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentReaper;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.capacity.CapacityService;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.capacity.RuntimeCapacityStore;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.file.DownloadService;
import io.github.jaeseongs95.opermand.app.file.StagedActionSettlement;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.TransferOutcomes;
import io.github.jaeseongs95.opermand.app.file.TransferSupport;
import io.github.jaeseongs95.opermand.app.file.UploadAdmission;
import io.github.jaeseongs95.opermand.app.file.UploadArtifactRelease;
import io.github.jaeseongs95.opermand.app.file.UploadService;
import io.github.jaeseongs95.opermand.app.history.HistoryService;
import io.github.jaeseongs95.opermand.app.journal.HistoryQuery;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.lifecycle.MaintenanceService;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupProtection;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupSequence;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReaper;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyService;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.risk.CommandRiskCatalogLoader;
import io.github.jaeseongs95.opermand.app.secret.CompositeSecretResolver;
import io.github.jaeseongs95.opermand.app.secret.SecretProvider;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorageConfiguration;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.StorageProtection;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit bean registrations for core {@code opermand-app} services that do not depend on the remote execution side.
 * Preserves {@link StartupStep} ordering via {@link Order} on the factory methods rather than on service classes.
 */
@Configuration(proxyBeanMethods = false)
@Import({DomainBeans.class, PrivateStorageConfiguration.class, AttachmentPrepConfiguration.class})
public class CoreAppConfiguration {

    // --- storage & lifecycle ---

    @Bean
    public ReapGate reapGate(MaintenanceStore maintenance, StorageProtection protection, PlatformTransactionManager tx) {
        return new ReapGate(maintenance, protection, tx);
    }

    @Bean
    public MaintenanceService maintenanceService(
        MaintenanceStore store,
        ObjectProvider<OperationQueueView> queueViewProvider,
        Clock clock,
        JsonMapper jsonMapper,
        PlatformTransactionManager tx
    ) {
        return new MaintenanceService(store, queueViewProvider, clock, jsonMapper, tx);
    }

    @Bean
    @Order(StartupStep.PROTECTION)
    public StartupProtection startupProtection(StorageProtection storageProtection) {
        return new StartupProtection(storageProtection);
    }

    @Bean
    public StartupSequence startupSequence(ObjectProvider<StartupStep> steps) {
        return new StartupSequence(steps);
    }

    // --- artifacts, attachments, outputs ---

    @Bean
    public ArtifactImporter artifactImporter(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        Digester digester,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new ArtifactImporter(registry, payloads, digester, clock, tx);
    }

    @Bean
    public ArtifactPinning artifactPinning(ArtifactRegistry registry) {
        return new ArtifactPinning(registry);
    }

    @Bean
    public QuarantineNotice quarantineNotice(ArtifactRegistry registry) {
        return new QuarantineNotice(registry);
    }

    @Bean
    public ArtifactReaper artifactReaper(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        ReapGate gate,
        Clock clock,
        QuarantineNotice quarantine,
        PlatformTransactionManager tx
    ) {
        return new ArtifactReaper(registry, payloads, gate, clock, quarantine, tx);
    }

    @Bean
    public AttachmentReaper attachmentReaper(
        AttachmentStore attachments,
        ReapGate gate,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new AttachmentReaper(attachments, gate, clock, tx);
    }

    @Bean
    public OutputReaper outputReaper(
        OutputManifestStore manifests,
        OutputPayloadStore payloads,
        ReapGate gate,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new OutputReaper(manifests, payloads, gate, clock, tx);
    }

    // --- files ---

    @Bean
    public TransferOutcomes transferOutcomes() {
        return new TransferOutcomes();
    }

    @Bean
    public TransferSupport transferSupport(TargetPlatformRegistry platforms) {
        return new TransferSupport(platforms);
    }

    @Bean
    public UploadArtifactRelease uploadArtifactRelease(ArtifactPinning pinning) {
        return new UploadArtifactRelease(pinning);
    }

    @Bean
    public UploadService uploadService(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        RemoteFileTransfer transfer,
        TransferSupport support,
        TransferOutcomes outcomes,
        TransferLimits limits,
        PlatformTransactionManager tx
    ) {
        return new UploadService(registry, payloads, transfer, support, outcomes, limits, tx);
    }

    @Bean
    public DownloadService downloadService(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        RemoteFileTransfer transfer,
        TransferSupport support,
        TransferOutcomes outcomes,
        TransferLimits limits,
        StagingTimes times,
        Digester digester,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new DownloadService(registry, payloads, transfer, support, outcomes, limits, times, digester, clock, tx);
    }

    @Bean
    public StagedFileService stagedFileService(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        ArtifactImporter importer,
        MaintenanceStore maintenance,
        UploadAdmission admission,
        OperationJournal journal,
        StagingTimes times,
        ArtifactUuidGenerator uuids,
        OperationIdGenerator operationIds,
        Digester digester,
        Clock clock,
        ObjectProvider<StagedRemoveStore> stagedRemoves,
        ObjectProvider<AuditLog> auditLog,
        PlatformTransactionManager tx
    ) {
        return new StagedFileService(
            registry, payloads, importer, maintenance, admission, journal, times,
            uuids, operationIds, digester, clock, stagedRemoves, auditLog, tx
        );
    }

    @Bean
    public StagedActionSettlement stagedActionSettlement(StagedFileService staged) {
        return new StagedActionSettlement(staged);
    }

    // --- capacity, desktop, device, history, policy, secret ---

    @Bean
    @Order(StartupStep.CAPACITY)
    public CapacityService capacityService(
        RuntimeCapacityStore store,
        MaintenanceStore maintenance,
        ConfiguredTargets configuredTargets,
        IntSupplier availableCpus,
        PlatformTransactionManager tx
    ) {
        return new CapacityService(store, maintenance, configuredTargets, availableCpus, tx);
    }

    @Bean
    public DesktopLeaseService desktopLeaseService(
        DesktopLeaseStore store,
        Digester digester,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new DesktopLeaseService(store, digester, clock, tx);
    }

    @Bean
    public DeviceTokenService deviceTokenService(
        DeviceTokenStore store,
        AuditLog auditLog,
        Digester digester,
        Clock clock,
        SecureRandom secureRandom
    ) {
        return new DeviceTokenService(store, auditLog, digester, clock, secureRandom);
    }

    @Bean
    public HistoryService historyService(HistoryQuery query, TargetSource targets, PlatformTransactionManager tx) {
        return new HistoryService(query, targets, tx);
    }

    @Bean
    public CommandPolicyService commandPolicyService(
        CommandPolicyStore store,
        MaintenanceStore maintenance,
        Digester digester,
        PlatformTransactionManager tx
    ) {
        return new CommandPolicyService(store, maintenance, digester, tx);
    }

    @Bean
    public CommandRiskCatalogLoader commandRiskCatalogLoader(JsonMapper jsonMapper) {
        return new CommandRiskCatalogLoader(jsonMapper);
    }

    @Bean
    public CompositeSecretResolver compositeSecretResolver(List<SecretProvider> providers) {
        return new CompositeSecretResolver(providers);
    }
}
