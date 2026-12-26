package io.github.jaeseongs95.opermand.server.assembly;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.policy.ConfiguredFilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.ProfileMetadataSource;
import io.github.jaeseongs95.opermand.app.remote.ProfileSource;
import io.github.jaeseongs95.opermand.app.remote.SessionPoolControl;
import io.github.jaeseongs95.opermand.app.remote.SshConnectionTester;
import io.github.jaeseongs95.opermand.app.remote.SshCredentialSource;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.target.ActiveTargetWorkCheck;
import io.github.jaeseongs95.opermand.app.target.CompositeSshCredentialSource;
import io.github.jaeseongs95.opermand.app.target.LiveTargetRegistry;
import io.github.jaeseongs95.opermand.app.target.ManagedProfileRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetSnapshot;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetStore;
import io.github.jaeseongs95.opermand.app.target.TargetManagementService;
import io.github.jaeseongs95.opermand.app.target.TargetOrigin;
import io.github.jaeseongs95.opermand.app.target.TargetSecretStore;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.schedule.AdmissionLimits;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.server.config.BridgeProperties;
import io.github.jaeseongs95.opermand.server.config.BridgeTargetsConverter;
import io.github.jaeseongs95.opermand.server.config.SecretValueConverter;
import io.github.jaeseongs95.opermand.server.config.StorageLocationValidator;
import io.github.jaeseongs95.opermand.server.keychain.KeychainConfiguration;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.JvmShutdownHandler;
import io.github.jaeseongs95.opermand.server.lifecycle.PortalLifecycle;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartBlocker;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.ShutdownHandler;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;
import io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry;
import io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceState;
import io.github.jaeseongs95.opermand.server.secret.LocalFileSecretStore;
import io.github.jaeseongs95.opermand.server.secret.VaultSecretStore;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileCatalog;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileEntry;
import io.github.jaeseongs95.opermand.ssh.profile.TomlProfileLoader;
import io.github.jaeseongs95.opermand.ssh.session.SessionReapSettings;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Product configuration assembly binding {@link BridgeProperties} ({@code BRIDGE_*}) to {@link PortalAssembly},
 * secret resolvers (U8), and process lifecycle management (U19).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BridgeProperties.class)
@Import({
    PortalAssembly.class,
    SecretValueConverter.class,
    BridgeTargetsConverter.class,
    KeychainConfiguration.class
})
public class SettingsAssembly {

    @Bean
    public StorageLocationValidator storageLocationValidator() {
        return new StorageLocationValidator();
    }

    @Bean
    @ConditionalOnMissingBean
    public StorageSettings storageSettings(BridgeProperties properties, StorageLocationValidator validator) {
        Path dataDir = properties.data().dir();
        if (dataDir == null) {
            throw new IllegalStateException("BRIDGE_DATA_DIR must be configured");
        }
        validator.validate(dataDir);
        ArtifactLimits limits = new ArtifactLimits(
            properties.transfer().budget().bytes(),
            properties.transfer().max().bytes(),
            ArtifactLimits.CHUNK_BYTES,
            ArtifactLimits.UPLOAD_TTL,
            ArtifactLimits.DEFAULT_DISK_MARGIN_BYTES
        );
        return StorageSettings.underDataDir(dataDir, limits, StagingTimes.defaults());
    }

    @Bean
    @ConditionalOnMissingBean
    public ConnectionFiles connectionFiles(BridgeProperties properties) {
        Path configPath = properties.config().path();
        if (configPath == null) {
            throw new IllegalStateException("BRIDGE_CONFIG_PATH must be configured");
        }
        Path dataDir = properties.data().dir();
        Path knownHosts;
        if (dataDir != null) {
            knownHosts = dataDir.toAbsolutePath().normalize().resolve("known_hosts");
        } else {
            Path parent = configPath.toAbsolutePath().normalize().getParent();
            knownHosts = parent != null ? parent.resolve("known_hosts") : Path.of("known_hosts").toAbsolutePath();
        }
        return new ConnectionFiles(configPath, knownHosts);
    }

    @Bean
    public SshSettings sshSettings(BridgeProperties properties, ConnectionFiles files) {
        return new SshSettings(
            SshSettings.DEFAULT_CONNECT_TIMEOUT,
            SshSettings.DEFAULT_HEARTBEAT_INTERVAL,
            SshSettings.DEFAULT_HEARTBEAT_NO_REPLY_MAX,
            SshSettings.DEFAULT_IDLE_PROBE_AFTER,
            SshSettings.DEFAULT_EXEC_REPLY_TIMEOUT,
            SshSettings.DEFAULT_CHANNEL_PERMITS,
            SshSettings.DEFAULT_CONSECUTIVE_OPEN_REJECTIONS,
            properties.host().resolvedMode(),
            files.knownHosts()
        );
    }

    @Bean
    public SessionReapSettings sessionReapSettings() {
        return SessionReapSettings.defaults();
    }

    @Bean
    public ConcurrencyLimits concurrencyLimits(BridgeProperties properties) {
        ConcurrencyLimits limits = ConcurrencyLimits.defaults();
        if (properties.max().concurrency() != null) {
            limits = limits.withGlobalConcurrency(new Capacity(properties.max().concurrency()));
        }
        if (properties.queue().capacity() != null) {
            limits = limits.withQueueCapacity(new Capacity(properties.queue().capacity()));
        }
        for (Target target : properties.targets().targets()) {
            if (target.maxConcurrency() instanceof CapacityOverride.Explicit(Capacity capacity)) {
                limits = limits.withTargetConcurrency(target.id(), capacity);
            }
            if (target.queueCapacity() instanceof CapacityOverride.Explicit(Capacity capacity)) {
                limits = limits.withTargetQueueCapacity(target.id(), capacity);
            }
        }
        return limits;
    }

    @Bean
    @Primary
    public io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource concurrencyLimitsSource(
        ConcurrencyLimits baseLimits,
        ObjectProvider<io.github.jaeseongs95.opermand.app.capacity.CapacityService> capacityServiceProvider,
        io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets configuredTargets
    ) {
        io.github.jaeseongs95.opermand.app.capacity.CapacityService service = capacityServiceProvider.getIfAvailable();
        if (service != null) {
            service.bindBaseLimits(baseLimits);
            // Keep a ConcurrencyLimitsSource-only wrapper so Spring does not register CapacityService as a second StartupStep bean.
            return new ConcurrencyLimitsView(service);
        }
        return () -> io.github.jaeseongs95.opermand.app.capacity.CapacityService.mergeTargetOverrides(
            baseLimits, configuredTargets.entries()
        );
    }

    @Bean
    public AdmissionLimits admissionLimits() {
        return AdmissionLimits.defaults();
    }

    @Bean
    public ApprovalPolicy approvalPolicy(BridgeProperties properties) {
        return new ApprovalPolicy(new Capacity(properties.request().capacity()));
    }

    @Bean
    public ExecutionLimits executionLimits() {
        return ExecutionLimits.defaults();
    }

    @Bean
    public ProfileCatalog profileCatalog(TomlProfileLoader loader, ConnectionFiles files) {
        return loader.load(files.profileFile());
    }

    @Bean
    public ManagedTargetSnapshot bootstrapManagedSnapshot(BridgeProperties properties, ProfileCatalog catalog, Clock clock) {
        Instant now = clock.instant();
        Map<ProfileAlias, ManagedProfileRecord> profilesByAlias = new LinkedHashMap<>();
        for (ProfileEntry entry : catalog.entries()) {
            profilesByAlias.putIfAbsent(
                entry.alias(),
                new ManagedProfileRecord(
                    entry.alias(),
                    null,
                    TargetOrigin.BOOTSTRAP,
                    entry.connection(),
                    entry.options().cert(),
                    entry.options().keychainEntry(),
                    null,
                    null,
                    null,
                    now
                )
            );
        }
        List<ManagedTargetRecord> targets = new ArrayList<>();
        for (Target target : properties.targets().targets()) {
            targets.add(new ManagedTargetRecord(target, TargetOrigin.BOOTSTRAP, now));
        }
        return new ManagedTargetSnapshot(1L, now, List.copyOf(profilesByAlias.values()), targets);
    }

    /**
     * Live hot-reloadable registry backing {@link TargetSource}, {@link ConfiguredTargets}, {@code ProfileSource},
     * and {@link ProfileMetadataSource}. Keeps bean name {@code "targetSource"} so {@code expandOnStart} validates
     * bootstrap targets before running DB migrations.
     */
    @Bean(name = "targetSource")
    public LiveTargetRegistry targetSource(ManagedTargetSnapshot bootstrapManagedSnapshot, Digester digester) {
        return new LiveTargetRegistry(bootstrapManagedSnapshot, digester);
    }

    @Bean
    @Primary
    public ProfileSource liveProfileSource(LiveTargetRegistry targetSource) {
        // Keep a ProfileSource-only wrapper so @Primary does not also compete for TargetSource or ConfiguredTargets.
        return new LiveProfileSourceView(targetSource);
    }

    @Bean
    @Primary
    public SshCredentialSource compositeSshCredentialSource(
        LiveTargetRegistry targetSource,
        io.github.jaeseongs95.opermand.ssh.profile.EnvironmentCredentialSource environmentCredentialSource,
        ObjectProvider<TargetSecretStore> targetSecretStore
    ) {
        return new CompositeSshCredentialSource(targetSource, environmentCredentialSource, targetSecretStore.getIfAvailable());
    }

    public record TargetManagementCollaborators(
        ActiveTargetWorkCheck activeTargetWorkCheck,
        SessionPoolControl sessionPoolControl,
        SshConnectionTester sshConnectionTester,
        AuditLog auditLog,
        PlatformTransactionManager transactionManager,
        Digester digester
    ) {
    }

    @Bean
    @ConditionalOnMissingBean(io.github.jaeseongs95.opermand.app.target.TargetManagementPort.class)
    public TargetManagementCollaborators targetManagementCollaborators(
        ActiveTargetWorkCheck activeTargetWorkCheck,
        SessionPoolControl sessionPoolControl,
        SshConnectionTester sshConnectionTester,
        AuditLog auditLog,
        PlatformTransactionManager transactionManager,
        Digester digester
    ) {
        return new TargetManagementCollaborators(
            activeTargetWorkCheck,
            sessionPoolControl,
            sshConnectionTester,
            auditLog,
            transactionManager,
            digester
        );
    }

    @Bean
    @org.springframework.core.annotation.Order(io.github.jaeseongs95.opermand.app.lifecycle.StartupStep.TARGETS)
    @ConditionalOnMissingBean(io.github.jaeseongs95.opermand.app.target.TargetManagementPort.class)
    public TargetManagementService targetManagementService(
        LiveTargetRegistry targetSource,
        ManagedTargetStore managedTargetStore,
        ObjectProvider<TargetSecretStore> targetSecretStore,
        TargetManagementCollaborators collaborators,
        Clock clock,
        ManagedTargetSnapshot bootstrapManagedSnapshot
    ) {
        return new TargetManagementService(
            targetSource,
            managedTargetStore,
            targetSecretStore.getIfAvailable(),
            collaborators.activeTargetWorkCheck(),
            collaborators.sessionPoolControl(),
            collaborators.sshConnectionTester(),
            collaborators.auditLog(),
            collaborators.transactionManager(),
            collaborators.digester(),
            clock,
            bootstrapManagedSnapshot
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public FilePathPolicy filePathPolicy(TargetSource targets, ObjectProvider<CommandPolicyStore> policyProvider) {
        CommandPolicyStore policies = policyProvider.getIfAvailable(EmptyPolicyStore::new);
        return new ConfiguredFilePathPolicy(targets, policies);
    }

    private record ConcurrencyLimitsView(io.github.jaeseongs95.opermand.app.capacity.CapacityService service)
        implements io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource {
        @Override
        public io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits currentLimits() {
            return service.currentLimits();
        }
    }

    private record LiveProfileSourceView(LiveTargetRegistry targetSource) implements ProfileSource {
        @Override
        public io.github.jaeseongs95.opermand.app.remote.ProfileLookup lookup(
            io.github.jaeseongs95.opermand.domain.target.ProfileAlias alias
        ) {
            return targetSource.lookup(alias);
        }
    }

    private static final class EmptyPolicyStore implements CommandPolicyStore {
        @Override
        public PolicySnapshot current() {
            return new PolicySnapshot(0L, CommandPolicyDocument.empty());
        }

        @Override
        public TargetPolicy targetPolicy(io.github.jaeseongs95.opermand.domain.id.TargetId targetId) {
            return TargetPolicy.none();
        }

        @Override
        public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
            return new PolicySnapshot(expectedRevision + 1, next);
        }
    }

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(8);
        scheduler.setThreadNamePrefix("portal-timer-");
        scheduler.setDaemon(true);
        scheduler.setThreadFactory(new org.springframework.scheduling.concurrent.CustomizableThreadFactory("portal-timer-") {
            @Override
            public @NonNull Thread createThread(@NonNull Runnable runnable) {
                Thread thread = super.createThread(runnable);
                thread.setDaemon(true);
                thread.setContextClassLoader(SettingsAssembly.class.getClassLoader());
                return thread;
            }
        });
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(Math.toIntExact(io.github.jaeseongs95.opermand.server.PortalServerApplication.PARENT_SHUTDOWN_SECONDS));
        return scheduler;
    }

    @Bean
    @Primary
    public TaskExecutor taskExecutor() {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("portal-work-");
        executor.setVirtualThreads(true);
        executor.setTaskTerminationTimeout(5_000L);
        return executor;
    }

    @Bean
    public LocalFileSecretStore localFileSecretStore(BridgeProperties properties, PrivateStorages privateStorages) {
        return new LocalFileSecretStore(properties.secret().store().dir(), privateStorages);
    }

    @Bean
    public VaultSecretStore vaultSecretStore(
        BridgeProperties properties,
        LocalFileSecretStore localFileSecretStore,
        ObjectProvider<JsonMapper> jsonMapperProvider
    ) {
        return new VaultSecretStore(
            properties.vault().url(),
            properties.vault().mount(),
            properties.vault().token().ref(),
            localFileSecretStore,
            jsonMapperProvider.getIfAvailable()
        );
    }

    @Bean
    public SystemdEntry systemdEntry() {
        return new SystemdEntry();
    }

    @Bean
    public RestartBlocker maintenanceRestartBlocker(MaintenanceStore maintenanceStore) {
        Objects.requireNonNull(maintenanceStore, "maintenanceStore");
        return new RestartBlocker() {
            @Override
            public String blockerName() {
                return "maintenance";
            }

            @Override
            public boolean isBusy() {
                return maintenanceStore.occupied();
            }
        };
    }

    @Bean
    public RestartBlocker operationsRestartBlocker(OperationQueueView queueView) {
        Objects.requireNonNull(queueView, "queueView");
        return new RestartBlocker() {
            @Override
            public String blockerName() {
                return "operations";
            }

            @Override
            public boolean isBusy() {
                return queueView.counts().open() > 0;
            }
        };
    }

    @Bean
    public RestartBlocker desktopLeasesRestartBlocker(DesktopLeaseStore leaseStore) {
        Objects.requireNonNull(leaseStore, "leaseStore");
        return new RestartBlocker() {
            @Override
            public String blockerName() {
                return "desktop_leases";
            }

            @Override
            public boolean isBusy() {
                return leaseStore.countOpen() > 0L;
            }
        };
    }

    @Bean
    public RestartBlocker artifactsRestartBlocker(ArtifactRegistry artifactRegistry) {
        Objects.requireNonNull(artifactRegistry, "artifactRegistry");
        return new RestartBlocker() {
            @Override
            public String blockerName() {
                return "artifacts";
            }

            @Override
            public boolean isBusy() {
                return artifactRegistry.hasActiveTransfers();
            }
        };
    }

    @Bean
    public RestartGate restartGate(List<RestartBlocker> blockers) {
        return new RestartGate(blockers);
    }

    @Bean
    @ConditionalOnMissingBean
    public ShutdownHandler shutdownHandler(
        ConfigurableApplicationContext context,
        Clock clock,
        Environment environment
    ) {
        boolean exitJvmOnShutdown = Boolean.parseBoolean(environment.getProperty("opermand.lifecycle.exit-jvm-on-shutdown", "false"));
        return new JvmShutdownHandler(context, clock, exitJvmOnShutdown);
    }

    @Bean
    public RestartRequester restartRequester(RestartGate gate, SystemdEntry systemdEntry, Environment environment, ShutdownHandler shutdownHandler) {
        SupervisorKind supervisor = systemdEntry.detectSupervisor(environment, WindowsServiceState.DEFAULT.isActive());
        return new ExitCodeRestartRequester(gate, supervisor, shutdownHandler);
    }

    @Bean
    public StartupFailureGuard startupFailureGuard(BridgeProperties properties, StorageSettings storageSettings) {
        Path dir = properties.data().dir();
        if (dir == null) {
            Path parent = storageSettings.artifactsFolder().toAbsolutePath().normalize().getParent();
            dir = parent != null ? parent : storageSettings.artifactsFolder().toAbsolutePath().normalize();
        }
        return new StartupFailureGuard(dir);
    }

    @Bean
    public PortalLifecycle portalLifecycle(RestartRequester restartRequester, StartupFailureGuard startupFailureGuard, ShutdownHandler shutdownHandler) {
        return new PortalLifecycle(restartRequester, startupFailureGuard, shutdownHandler);
    }

    @Bean
    public WebSecuritySettings webSecuritySettings(
        BridgeProperties properties,
        Environment environment,
        ObjectProvider<ConfiguredTargets> configuredTargetsProvider
    ) {
        ConfiguredTargets configuredTargets = configuredTargetsProvider != null ? configuredTargetsProvider.getIfAvailable() : null;
        boolean multiTarget = configuredTargets != null
            ? configuredTargets.entries().size() > 1
            : properties.targets().targets().size() > 1;
        String forwardStrategy = environment.getProperty("server.forward-headers-strategy", "").trim();
        boolean trustProxy = Boolean.parseBoolean(environment.getProperty("opermand.admin.trust-proxy", "false"))
            || "framework".equalsIgnoreCase(forwardStrategy)
            || "native".equalsIgnoreCase(forwardStrategy);
        return new WebSecuritySettings(
            AdminAuthMode.parse(properties.admin().auth().mode()),
            properties.mcp().token(),
            properties.admin().token(),
            properties.admin().origin(),
            properties.oidc().issuer(),
            properties.oidc().client().id(),
            properties.oidc().client().secret(),
            properties.oidc().owner().subject(),
            properties.ui().ticket().key(),
            properties.display().name(),
            properties.target().display().name(),
            multiTarget,
            properties.ui().enabled(),
            trustProxy,
            properties.viewer().token(),
            properties.operator().token(),
            Duration.ofSeconds(properties.step().up().window().seconds()),
            properties.mcp().resolvedAgentTokens(),
            Duration.ofSeconds(properties.admin().session().idle().seconds()),
            Duration.ofSeconds(properties.admin().session().max().seconds())
        );
    }

    @Bean
    public SourceOffer sourceOffer(BridgeProperties properties) {
        Package pkg = SettingsAssembly.class.getPackage();
        String version = pkg != null ? pkg.getImplementationVersion() : null;
        return SourceOffer.resolve(properties.source().url(), version);
    }

    /** Ensures core parent settings beans validate cleanly before {@code expandOnStart} applies new DB migrations. */
    @Bean
    public static BeanFactoryPostProcessor validateTargetsBeforeDatabaseMigration() {
        return beanFactory -> {
            if (!beanFactory.containsBeanDefinition("expandOnStart")) {
                return;
            }
            List<String> preMigrationBeans = findPresentPreMigrationBeans(beanFactory);
            if (preMigrationBeans.isEmpty()) {
                return;
            }
            BeanDefinition expandDef = beanFactory.getBeanDefinition("expandOnStart");
            List<String> dependsOn = mergeUniqueDependencies(expandDef.getDependsOn(), preMigrationBeans);
            expandDef.setDependsOn(dependsOn.toArray(String[]::new));
        };
    }

    private static List<String> findPresentPreMigrationBeans(
        org.springframework.beans.factory.config.ConfigurableListableBeanFactory beanFactory
    ) {
        List<String> present = new ArrayList<>();
        for (String candidate : List.of("storageSettings", "sshSettings", "targetSource", "webSecuritySettings", "concurrencyLimits")) {
            if (beanFactory.containsBeanDefinition(candidate)) {
                present.add(candidate);
            }
        }
        return present;
    }

    private static List<String> mergeUniqueDependencies(String[] existing, List<String> additions) {
        List<String> merged = new ArrayList<>();
        if (existing != null) {
            appendUnique(merged, List.of(existing));
        }
        appendUnique(merged, additions);
        return merged;
    }

    private static void appendUnique(List<String> target, List<String> candidates) {
        for (String name : candidates) {
            if (!target.contains(name)) {
                target.add(name);
            }
        }
    }

    @Bean
    public OAuthServerSettings oauthServerSettings(BridgeProperties properties, ObjectProvider<StorageRoots> storageRootsProvider) {
        StorageRoots roots = storageRootsProvider.getIfAvailable();
        Path keyDir = resolveOAuthKeyDirectory(properties, roots);
        return new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(
                properties.oauth().enabled(),
                properties.admin().oauth().enabled(),
                properties.oauth().paused(),
                properties.oauth().publicUrl().url(),
                properties.oauth().authorization().url(),
                properties.admin().oauth().mcp().resource().url()
            ),
            keyDir,
            properties.oauth().force().off()
        );
    }

    private static Path resolveOAuthKeyDirectory(BridgeProperties properties, StorageRoots roots) {
        Path configuredDir = properties.oauth().key().directory();
        if (configuredDir != null) {
            return configuredDir;
        }
        return roots != null ? roots.keyring().resolve("oauth") : null;
    }

    @Bean
    public OAuthServerSettings.RuntimePolicyHolder oauthRuntimePolicyHolder(BridgeProperties properties) {
        return new OAuthServerSettings.RuntimePolicyHolder(properties.oauth().toRuntimePolicy());
    }

    @Bean
    public OAuthServerSettings.KeyRingHolder oauthKeyRingHolder() {
        return new OAuthServerSettings.KeyRingHolder();
    }
}
