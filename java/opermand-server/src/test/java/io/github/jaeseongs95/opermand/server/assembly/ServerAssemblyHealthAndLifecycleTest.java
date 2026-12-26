package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.server.config.BridgeProperties;
import io.github.jaeseongs95.opermand.server.health.StorageHealthIndicator;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class ServerAssemblyHealthAndLifecycleTest {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(ServerAssemblyHealthAndLifecycleTest.class);

    @VeridgerCase("SSH_PORTAL-TC-INT-1141")
    @Test
    @DisplayName("StorageHealthIndicator reports DOWN when data dir is missing or database fails and UP when both are healthy")
    void storageHealthIndicatorBoundaries(@TempDir Path tempDir) throws Exception {
        Path missingDataDir = tempDir.resolve("missing");
        StorageSettings missingSettings = StorageSettings.underDataDir(missingDataDir, ArtifactLimits.defaults(), StagingTimes.defaults());
        DataSource failingDs = failingDataSource();

        StorageHealthIndicator missingDirHealth = new StorageHealthIndicator(failingDs, missingSettings);
        assertThat(Objects.requireNonNull(missingDirHealth.health()).getStatus()).isEqualTo(Status.DOWN);

        Path existingDataDir = tempDir.resolve("existing");
        Files.createDirectories(existingDataDir);
        StorageSettings existingSettings = StorageSettings.underDataDir(existingDataDir, ArtifactLimits.defaults(), StagingTimes.defaults());
        StorageHealthIndicator failingDbHealth = new StorageHealthIndicator(failingDs, existingSettings);
        assertThat(Objects.requireNonNull(failingDbHealth.health()).getStatus()).isEqualTo(Status.DOWN);

        DataSource h2 = h2DataSource();
        StorageHealthIndicator healthy = new StorageHealthIndicator(h2, existingSettings);
        assertThat(Objects.requireNonNull(healthy.health()).getStatus()).isEqualTo(Status.UP);

        // Uses standard JDBC 4 Connection.isValid(5) without issuing vendor-specific SQL queries
        AtomicBoolean isValidResult = new AtomicBoolean(true);
        AtomicInteger seenTimeout = new AtomicInteger(-1);
        DataSource jdbc4Only = (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(),
            new Class<?>[] { DataSource.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getConnection" -> Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class },
                    (_, cMethod, cArgs) -> switch (cMethod.getName()) {
                        case "isValid" -> {
                            seenTimeout.set((Integer) cArgs[0]);
                            yield isValidResult.get();
                        }
                        case "close" -> null;
                        default -> throw new SQLException("Vendor query should not run: " + cMethod.getName());
                    }
                );
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "Jdbc4OnlyDataSource";
                default -> null;
            }
        );
        StorageHealthIndicator jdbc4Indicator = new StorageHealthIndicator(jdbc4Only, existingSettings);
        assertThat(Objects.requireNonNull(jdbc4Indicator.health()).getStatus()).isEqualTo(Status.UP);
        assertThat(seenTimeout.get()).isEqualTo(5);

        isValidResult.set(false);
        assertThat(Objects.requireNonNull(jdbc4Indicator.health()).getStatus()).isEqualTo(Status.DOWN);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1142")
    @Test
    @DisplayName("StartupFailureGuard handles incomplete markers, restore failures, write failures, and undeletable markers")
    void startupFailureGuardBoundaries(@TempDir Path tempDir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(tempDir);

        // Incomplete markers: missing target, blank target, missing backup, blank backup, missing attempts, blank attempts
        for (String badMarker : new String[] {
            "# comment only\nbackup=/tmp/b\nattempts=0\n",
            "target=\nbackup=/tmp/b\nattempts=0\n",
            "target=/tmp/t\nattempts=0\n",
            "target=/tmp/t\nbackup=\nattempts=0\n",
            "target=/tmp/t\nbackup=/tmp/b\n",
            "target=/tmp/t\nbackup=/tmp/b\nattempts=\n"
        }) {
            Files.writeString(guard.markerPath(), badMarker, StandardCharsets.UTF_8);
            assertThat(guard.handleStartupFailure(new RuntimeException("boom")))
                .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);
        }

        // Restore failure when target is a non-empty directory -> catches IOException and returns CONFIG_ERROR_EXIT_STATUS
        Path backupFile = tempDir.resolve("backup.env");
        Files.writeString(backupFile, "BRIDGE_UI_ENABLED=false\n", StandardCharsets.UTF_8);
        Path dirAsTarget = tempDir.resolve("target-is-dir");
        Files.createDirectories(dirAsTarget);
        Files.writeString(dirAsTarget.resolve("blocker"), "x", StandardCharsets.UTF_8);
        guard.writePending(dirAsTarget, backupFile);
        assertThat(guard.handleStartupFailure(new RuntimeException("boom")))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        // clearPendingOnHealthyStartup catches IOException when markerPath is a non-empty directory
        Files.deleteIfExists(guard.markerPath());
        Files.createDirectories(guard.markerPath());
        Files.writeString(guard.markerPath().resolve("child"), "x", StandardCharsets.UTF_8);
        guard.clearPendingOnHealthyStartup();
        assertThat(Files.isDirectory(guard.markerPath())).isTrue();

        // writePending throws UncheckedIOException when parent is blocked by a regular file
        Path blockedDir = tempDir.resolve("file-blocking-dir");
        Files.writeString(blockedDir, "file", StandardCharsets.UTF_8);
        StartupFailureGuard blockedGuard = new StartupFailureGuard(blockedDir);
        assertThatThrownBy(() -> blockedGuard.writePending(tempDir.resolve("a.env"), backupFile))
            .isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1143")
    @Test
    @DisplayName("SettingsAssembly covers null dataDir fallbacks, EmptyPolicyStore, forward-headers proxy trust, and ShutdownHandler")
    void settingsAssemblyFallbackBranches(@TempDir Path tempDir) throws Exception {
        SettingsAssembly assembly = new SettingsAssembly();
        Path configPath = tempDir.resolve("ssh-config.toml");
        BridgeProperties propsNoData = new BridgeProperties(
            null, null, null, null, null, null, null, null,
            new BridgeProperties.Config(configPath),
            new BridgeProperties.Data(null),
            null, null, null, null, null, null, null, null, null, null
        );

        var connFiles = assembly.connectionFiles(propsNoData);
        assertThat(connFiles.knownHosts()).isEqualTo(tempDir.toAbsolutePath().normalize().resolve("known_hosts"));

        StorageSettings storageSettings = StorageSettings.underDataDir(tempDir, ArtifactLimits.defaults(), StagingTimes.defaults());
        StartupFailureGuard guard = assembly.startupFailureGuard(propsNoData, storageSettings);
        assertThat(guard.markerPath().getParent()).isEqualTo(tempDir.toAbsolutePath().normalize());

        // Forward headers strategy: framework and native
        WebSecuritySettings fw = assembly.webSecuritySettings(propsNoData, new MockEnvironment().withProperty("server.forward-headers-strategy", "framework"), null);
        assertThat(fw.trustProxy()).isTrue();
        WebSecuritySettings nat = assembly.webSecuritySettings(propsNoData, new MockEnvironment().withProperty("server.forward-headers-strategy", "native"), null);
        assertThat(nat.trustProxy()).isTrue();

        // EmptyPolicyStore via ObjectProvider
        AtomicBoolean providerCalled = new AtomicBoolean();
        ObjectProvider<CommandPolicyStore> emptyPolicies = new ObjectProvider<>() {
            @Override
            public @NonNull CommandPolicyStore getObject(@Nullable Object @NonNull ... args) {
                throw new AssertionError("unused in test");
            }

            @Override
            public CommandPolicyStore getIfAvailable() {
                providerCalled.set(true);
                return null;
            }

            @Override
            public CommandPolicyStore getIfUnique() {
                return null;
            }

            @Override
            public @NonNull CommandPolicyStore getObject() {
                throw new AssertionError("unused in test");
            }
        };
        assertThat(assembly.filePathPolicy(TargetLookup.NotRegistered::new, emptyPolicies)).isNotNull();
        assertThat(providerCalled.get()).isTrue();

        // ShutdownHandler closes context asynchronously
        GenericApplicationContext ctx = new GenericApplicationContext();
        CountDownLatch closed = new CountDownLatch(1);
        ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) _ -> closed.countDown());
        ctx.refresh();
        assembly.shutdownHandler(
            ctx,
            java.time.Clock.systemUTC(),
            new MockEnvironment()
        ).shutdown(75);
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        long closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (ctx.isActive() && System.nanoTime() < closeDeadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        assertThat(ctx.isActive()).isFalse();

        // WindowsServiceEntry interrupted while awaiting stop with null handle
        io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceEntry entry =
            new io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceEntry(_ -> null);
        Thread.currentThread().interrupt();
        try {
            entry.startBlocking(null);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(entry.isRunning()).isFalse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        } finally {
            if (Thread.interrupted()) {
                LOG.debug("Cleared leftover interrupt flag after WindowsServiceEntry interruption test");
            }
        }

        // SystemdEntry blank INVOCATION_ID
        assertThat(new io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry()
            .isSupervised(new MockEnvironment().withProperty("INVOCATION_ID", "   "))).isFalse();

        // StorageBeans keyFile precedence (properties.keyFile vs settings.keyFile vs default)
        Path explicitPropKey = tempDir.resolve("prop.keys");
        Path explicitSettingKey = tempDir.resolve("setting.keys");
        StorageSettings withSettingKey = new StorageSettings(
            tempDir.resolve("artifacts"), tempDir.resolve("outputs"), tempDir.resolve("attachments"), tempDir.resolve("keyring"),
            explicitSettingKey, ArtifactLimits.defaults(), StagingTimes.defaults());
        StorageBeans beans = new StorageBeans(withSettingKey);
        var roots = beans.storageRoots();
        assertThat(beans.attachmentKeyLocation(roots, new PortalStorageProperties(explicitPropKey)).file()).isEqualTo(explicitPropKey);
        assertThat(beans.attachmentKeyLocation(roots, new PortalStorageProperties(null)).file()).isEqualTo(explicitSettingKey);

        // StorageStartup 5-arg constructor + maintenance occupied -> outputs.recover(...)
        AtomicBoolean recovered = new AtomicBoolean();
        AtomicBoolean artifactsReconciled = new AtomicBoolean();
        io.github.jaeseongs95.opermand.app.lifecycle.StartupProtection okProtection =
            new io.github.jaeseongs95.opermand.app.lifecycle.StartupProtection(io.github.jaeseongs95.opermand.app.storage.ProtectionCheck.Protected::new);
        io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore occupiedMaintenance =
            new io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore() {
                @Override
                public boolean occupied() {
                    return true;
                }

                @Override
                public Optional<java.time.Instant> reservedAt() {
                    return Optional.of(java.time.Instant.EPOCH);
                }

                @Override
                public void reserve(java.time.Instant reservedAt) {
                    // Unused.
                }

                @Override
                public void release() {
                    // Unused.
                }
            };
        io.github.jaeseongs95.opermand.store.artifact.ArtifactStartupCheck stubArtifacts =
            new io.github.jaeseongs95.opermand.store.artifact.ArtifactStartupCheck(null, null, null, null) {
                @Override
                public io.github.jaeseongs95.opermand.store.artifact.ArtifactReconciliation reconcile(java.util.function.Consumer<Runnable> inTransaction) {
                    artifactsReconciled.set(true);
                    inTransaction.accept(() -> { });
                    return null;
                }
            };
        io.github.jaeseongs95.opermand.store.output.OutputStartupCheck stubOutputs =
            new io.github.jaeseongs95.opermand.store.output.OutputStartupCheck(null, null) {
                @Override
                public void recover(java.time.Instant now, java.util.function.Consumer<Runnable> inTransaction) {
                    recovered.set(true);
                }
            };
        new StorageStartup(okProtection, occupiedMaintenance, stubArtifacts, stubOutputs, java.time.Clock.systemUTC()).run();
        assertThat(artifactsReconciled.get()).isTrue();
        assertThat(recovered.get()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1144")
    @Test
    @DisplayName("CoreAssembly rejects non-positive or excessive OAuth prune interval and initial delay bounds")
    void coreAssemblyValidatesOAuthPruneScheduleBounds() {
        CoreAssembly assembly = new CoreAssembly();
        ObjectProvider<org.springframework.scheduling.TaskScheduler> emptyScheduler = new ObjectProvider<>() {
            @Override public org.springframework.scheduling.@NonNull TaskScheduler getObject(@Nullable Object @NonNull ... args) { throw new AssertionError("unused in test"); }
            @Override public org.springframework.scheduling.TaskScheduler getIfAvailable() { return null; }
            @Override public org.springframework.scheduling.TaskScheduler getIfUnique() { return null; }
            @Override public org.springframework.scheduling.@NonNull TaskScheduler getObject() { throw new AssertionError("unused in test"); }
        };

        for (String prop : new String[] {"opermand.oauth.prune-interval-ms", "opermand.oauth.prune-initial-delay-ms"}) {
            for (String invalid : new String[] {"0", "-1", String.valueOf(CoreAssembly.MAX_OAUTH_PRUNE_DELAY_MS + 1L)}) {
                MockEnvironment env = new MockEnvironment().withProperty(prop, invalid);
                assertThatThrownBy(() -> assembly.coreSchedulingConfigurer(emptyScheduler, null, null, null, null, env))
                    .as("%s=%s", prop, invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(prop);
            }
            for (String valid : new String[] {"1", String.valueOf(CoreAssembly.MAX_OAUTH_PRUNE_DELAY_MS)}) {
                MockEnvironment env = new MockEnvironment().withProperty(prop, valid);
                assertThat(assembly.coreSchedulingConfigurer(emptyScheduler, null, null, null, null, env))
                    .as("%s=%s", prop, valid)
                    .isNotNull();
            }
        }
    }

    private static DataSource h2DataSource() {
        String url = "jdbc:h2:mem:health_check_unit;DB_CLOSE_DELAY=-1";
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return DriverManager.getConnection(url, "sa", "");
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return DriverManager.getConnection(url, username, password);
            }

            @Override
            public PrintWriter getLogWriter() {
                return null;
            }

            @Override
            public void setLogWriter(PrintWriter out) {
                // Unused in test stub.
            }

            @Override
            public void setLoginTimeout(int seconds) {
                // Unused in test stub.
            }

            @Override
            public int getLoginTimeout() {
                return 0;
            }

            @Override
            public Logger getParentLogger() {
                return Logger.getGlobal();
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                throw new SQLException("unsupported");
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return false;
            }
        };
    }

    private static DataSource failingDataSource() {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLException("database unreachable");
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                throw new SQLException("database unreachable");
            }

            @Override
            public PrintWriter getLogWriter() {
                return null;
            }

            @Override
            public void setLogWriter(PrintWriter out) {
                // Unused in test stub.
            }

            @Override
            public void setLoginTimeout(int seconds) {
                // Unused in test stub.
            }

            @Override
            public int getLoginTimeout() {
                return 0;
            }

            @Override
            public Logger getParentLogger() {
                return Logger.getGlobal();
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                throw new SQLException("unsupported");
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return false;
            }
        };
    }
}
