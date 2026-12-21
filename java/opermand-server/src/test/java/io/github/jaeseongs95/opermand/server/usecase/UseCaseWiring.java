package io.github.jaeseongs95.opermand.server.usecase;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;

import javax.sql.DataSource;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactImporter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentPrepConfiguration;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentReaper;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.config.DomainBeans;
import io.github.jaeseongs95.opermand.app.config.ExecutionAppConfiguration;
import io.github.jaeseongs95.opermand.app.file.DownloadService;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.UploadAdmission;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupSequence;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.file.TransferOutcomes;
import io.github.jaeseongs95.opermand.app.file.TransferSupport;
import io.github.jaeseongs95.opermand.app.file.UploadService;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorageConfiguration;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.StorageProtection;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.schedule.AdmissionLimits;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.store.StoreJdbcConfiguration;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactStoreConfiguration;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentStoreConfiguration;
import io.github.jaeseongs95.opermand.store.desktop.DesktopStoreConfiguration;
import io.github.jaeseongs95.opermand.store.device.DeviceStoreConfiguration;
import io.github.jaeseongs95.opermand.store.journal.JournalStoreConfiguration;
import io.github.jaeseongs95.opermand.store.maintenance.MaintenanceStoreConfiguration;
import io.github.jaeseongs95.opermand.store.migration.MigrationConfiguration;
import io.github.jaeseongs95.opermand.store.oauth.OAuthStoreConfiguration;
import io.github.jaeseongs95.opermand.store.output.OutputStoreConfiguration;
import io.github.jaeseongs95.opermand.store.policy.PolicyStoreConfiguration;
import io.github.jaeseongs95.opermand.store.session.SessionStoreConfiguration;
import io.github.jaeseongs95.opermand.store.sql.SqlStoreConfiguration;
import io.github.jaeseongs95.opermand.store.storage.StorageStoreConfiguration;
import io.github.jaeseongs95.opermand.store.target.TargetStoreConfiguration;

/**
 * The wiring of the use case slice using explicit {@code @Import} configurations (without component scanning): the execution/intake/recovery beans of
 * {@link ExecutionAppConfiguration}, storage adapters (excluding audit and capacity stores, which no use case of this slice touches), and the helper beans of
 * {@link DomainBeans}. Plain test classes: the SSH executor ({@link ScriptedExecutor}), the audit port ({@link RecordingAudit}), the two target platforms
 * ({@link TestPlatform}), the targets ({@link FixedTargets}) and a listener of terminal operations. The limits are small numbers a test can reach: four operations at
 * once, two on one target.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import({
    DomainBeans.class,
    PrivateStorageConfiguration.class,
    AttachmentPrepConfiguration.class,
    ExecutionAppConfiguration.class,
    StoreJdbcConfiguration.class,
    ArtifactStoreConfiguration.class,
    AttachmentStoreConfiguration.class,
    DesktopStoreConfiguration.class,
    DeviceStoreConfiguration.class,
    JournalStoreConfiguration.class,
    MaintenanceStoreConfiguration.class,
    MigrationConfiguration.class,
    OAuthStoreConfiguration.class,
    OutputStoreConfiguration.class,
    PolicyStoreConfiguration.class,
    SessionStoreConfiguration.class,
    SqlStoreConfiguration.class,
    StorageStoreConfiguration.class,
    TargetStoreConfiguration.class,
    TransferSupport.class,
    TransferOutcomes.class,
    QuarantineNotice.class,
    StartupSequence.class
})
@EnableJdbcRepositories(basePackages = "io.github.jaeseongs95.opermand.store")
class UseCaseWiring {

    private static final Logger LOG = LoggerFactory.getLogger(UseCaseWiring.class);

    @Bean
    ReapGate reapGate(MaintenanceStore maintenance, StorageProtection protection, PlatformTransactionManager tx) {
        return new ReapGate(maintenance, protection, tx);
    }

    @Bean
    AttachmentReaper attachmentReaper(AttachmentStore attachments, ReapGate gate, Clock clock, PlatformTransactionManager tx) {
        return new AttachmentReaper(attachments, gate, clock, tx);
    }

    @Bean
    ArtifactImporter artifactImporter(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        Digester digester,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new ArtifactImporter(registry, payloads, digester, clock, tx);
    }

    @Bean
    UploadService uploadService(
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
    DownloadService downloadService(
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
    StagedFileService stagedFileService(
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
    ConcurrencyLimits concurrencyLimits() {
        return ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(4)).withTargetConcurrency(new Capacity(2));
    }

    @Bean
    io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource concurrencyLimitsSource(
        ConcurrencyLimits limits,
        org.springframework.beans.factory.ObjectProvider<io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets> configuredTargetsProvider
    ) {
        io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets configuredTargets = configuredTargetsProvider.getIfAvailable();
        if (configuredTargets == null) {
            return () -> limits;
        }
        return () -> io.github.jaeseongs95.opermand.app.capacity.CapacityService.mergeTargetOverrides(
            limits, configuredTargets.entries()
        );
    }

    @Bean
    AdmissionLimits admissionLimits() {
        return AdmissionLimits.defaults();
    }

    @Bean
    ApprovalPolicy approvalPolicy() {
        return new ApprovalPolicy(new Capacity(100));
    }

    @Bean
    ExecutionLimits executionLimits() {
        return ExecutionLimits.defaults();
    }

    @Bean
    TransferLimits transferLimits() {
        return TransferLimits.defaults();
    }

    @Bean
    StagingTimes stagingTimes() {
        return StagingTimes.defaults();
    }

    /** No disk margin: a test must not fail because the disk of the machine is nearly full; the rule of the margin has its own tests in opermand-store. */
    @Bean
    ArtifactLimits artifactLimits() {
        return new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, ArtifactLimits.MAX_FILE_BYTES, ArtifactLimits.CHUNK_BYTES, ArtifactLimits.UPLOAD_TTL, 0);
    }

    /** The SFTP boundary, the other thing that is not real: it follows the contract of the adapter and answers what a test says. */
    @Bean
    ScriptedTransfer transfer(ScriptedExecutor executor) {
        return new ScriptedTransfer(executor);
    }

    /** One pool serves as the {@code TaskScheduler} (timers) and the {@code TaskExecutor} (the dispatcher and the executions). */
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(8);
        scheduler.setThreadNamePrefix("usecase-");
        return scheduler;
    }

    @Bean
    JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** The output folder is made by the store (private to its owner) below a temporary folder of this context. */
    @Bean
    StorageRoots storageRoots() throws IOException {
        Path base = Files.createTempDirectory("portal-usecase");
        return new StorageRoots(base.resolve("artifacts"), base.resolve("outputs"));
    }

    @Bean
    org.springframework.beans.factory.DisposableBean storageRootsCleanup(StorageRoots roots) {
        Path base = roots.artifacts().getParent();
        return () -> {
            if (base == null || !Files.exists(base)) {
                return;
            }
            try (java.util.stream.Stream<Path> walk = Files.walk(base)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // Best-effort test temp directory cleanup.
                    }
                });
            } catch (IOException ignored) {
                // Best-effort test temp directory cleanup.
            }
        };
    }

    @Bean
    RecordingAudit audit() {
        return new RecordingAudit();
    }

    @Bean
    FixedTargets targets(Digester digester) {
        return new FixedTargets(digester);
    }

    @Bean
    TestPlatform linuxPlatform(CommandClassifier classifier) {
        return new TestPlatform(TargetOs.LINUX, classifier);
    }

    @Bean
    TestPlatform windowsPlatform(CommandClassifier classifier) {
        return new TestPlatform(TargetOs.WINDOWS, classifier);
    }

    @Bean
    ScriptedExecutor executor() {
        return new ScriptedExecutor();
    }

    @Bean
    RecordingTerminalListener terminalListener() {
        return new RecordingTerminalListener();
    }

    @Bean
    UseCaseKit kit(Digester digester, FixedTargets targets, ChangeWaiters waiters, OperationJournal journal) {
        return new UseCaseKit(digester, targets, waiters, journal);
    }

    /** Enforces PostgreSQL aborted-transaction semantics (SQLState 25P02) on the embedded H2 DataSource across all @UseCaseTest suites. */
    @Bean
    static BeanPostProcessor pgAbortedTransactionDataSource() {
        Set<String> creators = Set.of("createStatement", "prepareStatement", "prepareCall");
        Set<String> executors = Set.of("execute", "executeQuery", "executeUpdate", "executeBatch", "executeLargeUpdate", "executeLargeBatch");
        return new BeanPostProcessor() {
            @Override
            public @Nullable Object postProcessAfterInitialization(@NonNull Object bean, @NonNull String beanName) throws BeansException {
                if (!(bean instanceof DataSource dataSource)) {
                    return bean;
                }
                return Proxy.newProxyInstance(UseCaseWiring.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(dataSource, method, args);
                    if ("getConnection".equals(method.getName()) && result instanceof Connection connection) {
                        return proxyConnection(connection, creators, executors);
                    }
                    return result;
                });
            }
        };
    }

    private static Connection proxyConnection(Connection delegate, Set<String> creators, Set<String> executors) {
        boolean[] aborted = {false};
        return (Connection) Proxy.newProxyInstance(UseCaseWiring.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            String name = method.getName();
            if ("rollback".equals(name) || "close".equals(name) || ("setAutoCommit".equals(name) && args != null && args.length == 1 && Boolean.TRUE.equals(args[0]))) {
                aborted[0] = false;
                return invoke(delegate, method, args);
            }
            if ("commit".equals(name) && aborted[0]) {
                aborted[0] = false;
                delegate.rollback();
                throw aborted25P02();
            }
            if (creators.contains(name)) {
                if (aborted[0]) {
                    throw aborted25P02();
                }
                Object created;
                try {
                    created = invoke(delegate, method, args);
                } catch (SQLException e) {
                    markAborted(delegate, aborted);
                    throw e;
                }
                if (created instanceof CallableStatement c) {
                    return proxyStatement(c, CallableStatement.class, delegate, aborted, executors);
                }
                if (created instanceof PreparedStatement p) {
                    return proxyStatement(p, PreparedStatement.class, delegate, aborted, executors);
                }
                if (created instanceof Statement s) {
                    return proxyStatement(s, Statement.class, delegate, aborted, executors);
                }
                return created;
            }
            if (("setSavepoint".equals(name) || "releaseSavepoint".equals(name)) && aborted[0]) {
                throw aborted25P02();
            }
            return invoke(delegate, method, args);
        });
    }

    private static <T extends Statement> T proxyStatement(T statement, Class<T> iface, Connection connection, boolean[] aborted, Set<String> executors) {
        return iface.cast(Proxy.newProxyInstance(UseCaseWiring.class.getClassLoader(), new Class<?>[] {iface}, (proxy, method, args) -> {
            if (executors.contains(method.getName())) {
                if (aborted[0]) {
                    throw aborted25P02();
                }
                try {
                    return invoke(statement, method, args);
                } catch (SQLException e) {
                    markAborted(connection, aborted);
                    throw e;
                }
            }
            return invoke(statement, method, args);
        }));
    }

    private static void markAborted(Connection connection, boolean[] aborted) {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) {
                aborted[0] = true;
            }
        } catch (SQLException ex) {
            LOG.debug("Could not inspect JDBC connection state after SQL failure", ex);
        }
    }

    private static SQLException aborted25P02() {
        return new SQLException("ERROR: current transaction is aborted, commands ignored until end of transaction block", "25P02");
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }
}
