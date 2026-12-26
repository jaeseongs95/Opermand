package io.github.jaeseongs95.opermand.server.assembly;

import java.security.SecureRandom;
import java.time.Clock;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.id.ArtifactIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.StoreJdbcConfiguration;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactChunkRowRepository;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactMapper;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactRowRepository;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactStartupCheck;
import io.github.jaeseongs95.opermand.store.artifact.FileArtifactPayloadStore;
import io.github.jaeseongs95.opermand.store.artifact.JdbcArtifactRegistry;
import io.github.jaeseongs95.opermand.store.artifact.JdbcStagedRemoveStore;
import io.github.jaeseongs95.opermand.store.artifact.RetainedPayloads;
import io.github.jaeseongs95.opermand.store.artifact.StagedActionRowRepository;
import io.github.jaeseongs95.opermand.store.artifact.StagedRemoveRowRepository;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentStoreConfiguration;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.store.audit.JdbcAuditLog;
import io.github.jaeseongs95.opermand.store.audit.JdbcRefusalStreakLog;
import io.github.jaeseongs95.opermand.store.capacity.CapacityMapper;
import io.github.jaeseongs95.opermand.store.capacity.JdbcRuntimeCapacityStore;
import io.github.jaeseongs95.opermand.store.capacity.RuntimeCapacityRowRepository;
import io.github.jaeseongs95.opermand.store.capacity.RuntimeCapacityTargetRowRepository;
import io.github.jaeseongs95.opermand.store.desktop.DesktopLeaseRowRepository;
import io.github.jaeseongs95.opermand.store.desktop.JdbcDesktopLeaseStore;
import io.github.jaeseongs95.opermand.store.device.JdbcDeviceTokenStore;
import io.github.jaeseongs95.opermand.store.journal.JournalStoreConfiguration;
import io.github.jaeseongs95.opermand.store.maintenance.JdbcMaintenanceStore;
import io.github.jaeseongs95.opermand.store.maintenance.MaintenanceReservationRowRepository;
import io.github.jaeseongs95.opermand.store.migration.ExpandOnStart;
import io.github.jaeseongs95.opermand.store.migration.Migrations;
import io.github.jaeseongs95.opermand.store.oauth.FileOAuthSigningKeyStore;
import io.github.jaeseongs95.opermand.store.oauth.JdbcOAuthRepository;
import io.github.jaeseongs95.opermand.store.output.CommandOutputFormatRowRepository;
import io.github.jaeseongs95.opermand.store.output.CommandOutputPageRowRepository;
import io.github.jaeseongs95.opermand.store.output.CommandOutputRowRepository;
import io.github.jaeseongs95.opermand.store.output.FileOutputPayloadStore;
import io.github.jaeseongs95.opermand.store.output.JdbcOutputManifestStore;
import io.github.jaeseongs95.opermand.store.output.OutputConfiguration;
import io.github.jaeseongs95.opermand.store.output.OutputFiles;
import io.github.jaeseongs95.opermand.store.output.OutputLimits;
import io.github.jaeseongs95.opermand.store.output.OutputMapper;
import io.github.jaeseongs95.opermand.store.output.OutputStartupCheck;
import io.github.jaeseongs95.opermand.store.policy.CommandPolicyRowRepository;
import io.github.jaeseongs95.opermand.store.policy.JdbcCommandPolicyStore;
import io.github.jaeseongs95.opermand.store.policy.PolicyMapper;
import io.github.jaeseongs95.opermand.store.policy.PolicyNameRowRepository;
import io.github.jaeseongs95.opermand.store.policy.PolicyRuleRowRepository;
import io.github.jaeseongs95.opermand.store.session.JdbcAdminSessionStore;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;
import io.github.jaeseongs95.opermand.store.storage.PrivateStorageProtection;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRowRepository;
import io.github.jaeseongs95.opermand.store.target.FileTargetSecretStore;
import io.github.jaeseongs95.opermand.store.target.JdbcActiveTargetWorkCheck;
import io.github.jaeseongs95.opermand.store.target.JdbcManagedTargetStore;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full Spring Data JDBC and persistence-adapter composition root for {@code opermand-server}.
 * {@code StoreJdbcConfiguration}, {@code JournalStoreConfiguration}, and {@code AttachmentStoreConfiguration} remain
 * reusable for {@code opermand-migrate}'s isolated {@code MigrationStoreWiring}.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    StoreJdbcConfiguration.class,
    JournalStoreConfiguration.class,
    AttachmentStoreConfiguration.class,
    OutputConfiguration.class
})
@EnableJdbcRepositories(basePackages = "io.github.jaeseongs95.opermand.store")
public class StoreAssembly {

    // --- SQL, storage protection, migrations ---

    @Bean
    public SqlBuilder sqlBuilder(DataSource dataSource) {
        return new SqlBuilder(dataSource);
    }

    @Bean
    public PrivateStorageProtection privateStorageProtection(StorageRoots roots, PrivateStorages storages) {
        return new PrivateStorageProtection(roots, storages);
    }

    @Bean
    public Migrations migrations(Clock clock, DataSource dataSource) {
        return new Migrations(clock, dataSource);
    }

    @Bean
    public ExpandOnStart expandOnStart(Migrations migrations) {
        return new ExpandOnStart(migrations);
    }

    // --- audit, device, session ---

    @Bean
    public JdbcAuditLog jdbcAuditLog(JdbcClient jdbc, Clock clock, UtcTimestamps timestamps) {
        return new JdbcAuditLog(jdbc, clock, timestamps);
    }

    @Bean
    public JdbcRefusalStreakLog jdbcRefusalStreakLog(JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcRefusalStreakLog(jdbcOperations, timestamps);
    }

    @Bean
    public JdbcDeviceTokenStore jdbcDeviceTokenStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcDeviceTokenStore(jdbc, jdbcOperations, timestamps);
    }

    @Bean
    public JdbcAdminSessionStore jdbcAdminSessionStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcAdminSessionStore(jdbc, jdbcOperations, timestamps);
    }

    // --- policy, capacity, desktop, maintenance ---

    @Bean
    public PolicyMapper policyMapper() {
        return new PolicyMapper();
    }

    @Bean
    public JdbcCommandPolicyStore jdbcCommandPolicyStore(
        CommandPolicyRowRepository policies,
        PolicyRuleRowRepository rules,
        PolicyNameRowRepository names,
        JdbcAggregateOperations aggregates,
        PolicyMapper mapper,
        JdbcOperations jdbcOperations
    ) {
        return new JdbcCommandPolicyStore(policies, rules, names, aggregates, mapper, jdbcOperations);
    }

    @Bean
    public CapacityMapper capacityMapper() {
        return new CapacityMapper();
    }

    @Bean
    public JdbcRuntimeCapacityStore jdbcRuntimeCapacityStore(
        RuntimeCapacityRowRepository capacities,
        RuntimeCapacityTargetRowRepository targets,
        JdbcAggregateOperations aggregates,
        CapacityMapper mapper,
        JdbcOperations jdbcOperations
    ) {
        return new JdbcRuntimeCapacityStore(capacities, targets, aggregates, mapper, jdbcOperations);
    }

    @Bean
    public JdbcDesktopLeaseStore jdbcDesktopLeaseStore(DesktopLeaseRowRepository rows, JdbcAggregateOperations aggregates) {
        return new JdbcDesktopLeaseStore(rows, aggregates);
    }

    @Bean
    public JdbcMaintenanceStore jdbcMaintenanceStore(MaintenanceReservationRowRepository reservations, JdbcAggregateOperations aggregates) {
        return new JdbcMaintenanceStore(reservations, aggregates);
    }

    // --- oauth & target ---

    @Bean
    public FileOAuthSigningKeyStore fileOAuthSigningKeyStore(PrivateStorages privateStorages) {
        return new FileOAuthSigningKeyStore(privateStorages);
    }

    @Bean
    public JdbcOAuthRepository jdbcOAuthRepository(
        NamedParameterJdbcTemplate jdbc,
        UtcTimestamps timestamps,
        JsonMapper jsonMapper,
        SqlBuilder sqlBuilder
    ) {
        return new JdbcOAuthRepository(jdbc, timestamps, jsonMapper, sqlBuilder);
    }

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
    public JdbcActiveTargetWorkCheck jdbcActiveTargetWorkCheck(JdbcClient jdbc, DesktopLeaseStore desktopLeases) {
        return new JdbcActiveTargetWorkCheck(jdbc, desktopLeases);
    }

    @Bean
    public JdbcManagedTargetStore jdbcManagedTargetStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        return new JdbcManagedTargetStore(jdbc, jdbcOperations, timestamps);
    }

    // --- output ---

    @Bean
    public OutputMapper outputMapper() {
        return new OutputMapper();
    }

    @Bean
    public OutputFiles outputFiles(StorageRoots roots, PrivateStorages storages) {
        return new OutputFiles(roots, storages);
    }

    @Bean
    public FileOutputPayloadStore fileOutputPayloadStore(
        OutputFiles files,
        Digester digester,
        OutputLimits limits,
        ChunkedAeadCodec codec
    ) {
        return new FileOutputPayloadStore(files, digester, limits, codec);
    }

    @Bean
    public JdbcOutputManifestStore jdbcOutputManifestStore(
        CommandOutputRowRepository outputs,
        CommandOutputFormatRowRepository formats,
        CommandOutputPageRowRepository pages,
        StorageBudgetRowRepository budgets,
        JdbcAggregateOperations aggregates,
        OutputMapper mapper,
        OperationIdGenerator ids,
        OutputLimits limits,
        Clock clock
    ) {
        return new JdbcOutputManifestStore(outputs, formats, pages, budgets, aggregates, mapper, ids, limits, clock);
    }

    @Bean
    public OutputStartupCheck outputStartupCheck(OutputManifestStore manifests, OutputPayloadStore payloads) {
        return new OutputStartupCheck(manifests, payloads);
    }

    // --- artifact ---

    @Bean
    public ArtifactMapper artifactMapper() {
        return new ArtifactMapper();
    }

    @Bean
    public FileArtifactPayloadStore fileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages, ChunkedAeadCodec codec) {
        return new FileArtifactPayloadStore(roots, storages, codec);
    }

    @Bean
    public JdbcArtifactRegistry jdbcArtifactRegistry(
        ArtifactRowRepository artifacts,
        ArtifactChunkRowRepository chunks,
        StagedActionRowRepository actions,
        StagedRemoveRowRepository stagedRemoves,
        StorageBudgetRowRepository budgets,
        JdbcAggregateOperations aggregates,
        ArtifactMapper mapper,
        RetainedPayloads retained,
        ArtifactIdGenerator ids,
        ArtifactLimits limits
    ) {
        return new JdbcArtifactRegistry(artifacts, chunks, actions, stagedRemoves, budgets, aggregates, mapper, retained, ids, limits);
    }

    @Bean
    public JdbcStagedRemoveStore jdbcStagedRemoveStore(StagedRemoveRowRepository rows) {
        return new JdbcStagedRemoveStore(rows);
    }

    @Bean
    public ArtifactStartupCheck artifactStartupCheck(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        Digester digester,
        QuarantineNotice quarantine
    ) {
        return new ArtifactStartupCheck(registry, payloads, digester, quarantine);
    }
}
