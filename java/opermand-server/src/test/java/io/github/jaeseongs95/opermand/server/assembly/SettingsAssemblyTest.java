package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.data.jdbc.autoconfigure.DataJdbcRepositoriesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.secret.SecretResolver;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.PortalLifecycle;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies {@link SettingsAssembly} binds all {@code BRIDGE_*} properties into the real product beans
 * without any test-only defaults class.
 */
@VeridgerKind("INT")
class SettingsAssemblyTest {

    private static final String FINGERPRINT = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU";

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                DataSourceAutoConfiguration.class,
                DataSourceTransactionManagerAutoConfiguration.class,
                JdbcTemplateAutoConfiguration.class,
                JdbcClientAutoConfiguration.class,
                DataJdbcRepositoriesAutoConfiguration.class,
                JacksonAutoConfiguration.class,
                ValidationAutoConfiguration.class
            ))
            .withUserConfiguration(SettingsAssembly.class)
            .withPropertyValues(
                "spring.datasource.url=jdbc:h2:mem:settings_assembly_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1",
                "spring.datasource.username=sa",
                "spring.datasource.password="
            );
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1145")
    @Test
    @DisplayName("binds BRIDGE_* properties into StorageSettings, SshSettings, ConcurrencyLimits, TargetSource (with jump host), SecretResolver, AuditLog, and PortalLifecycle")
    void bindsCompleteProductContextFromBridgeProperties(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path secretDir = root.resolve("secrets");
        storages.createFolder(secretDir);
        try (FileChannel ch = storages.open(secretDir.resolve("api-key"), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap("my-secret-key\n".getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new java.io.IOException("File channel write made no progress");
                }
            }
        }

        Path profiles = Files.writeString(root.resolve("profiles.toml"), """
            [[profiles]]
            name = "jump"
            host = "bastion.example"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "%s"
            readOnly = true

            [[profiles]]
            name = "app_ro"
            host = "app.internal"
            port = 22
            user = "ops"
            auth = "password"
            via = "jump"
            trustedHostKey = "%s"
            readOnly = true

            [[profiles]]
            name = "app_rw"
            host = "app.internal"
            port = 22
            user = "ops"
            auth = "password"
            via = "jump"
            trustedHostKey = "%s"
            readOnly = false
            """.formatted(FINGERPRINT, FINGERPRINT, FINGERPRINT), StandardCharsets.UTF_8);

        Map<String, Object> envMap = buildTestEnvMap(dataDir, profiles, secretDir);

        runner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", envMap)))
            .run(ctx -> {
                assertThat(ctx).hasNotFailed();
                StorageSettings storage = ctx.getBean(StorageSettings.class);
                assertThat(storage.artifactsFolder()).isEqualTo(dataDir.resolve("artifacts"));
                assertThat(storage.artifactLimits().maxFileBytes()).isEqualTo(2_097_152L);
                assertThat(storage.artifactLimits().budgetBytes()).isEqualTo(8_388_608L);

                SshSettings ssh = ctx.getBean(SshSettings.class);
                assertThat(ssh.hostKeyMode()).isEqualTo(HostKeyMode.STRICT);
                assertThat(ssh.knownHosts()).isEqualTo(dataDir.resolve("known_hosts"));

                ConcurrencyLimits concurrency = ctx.getBean(ConcurrencyLimits.class);
                assertThat(concurrency.globalConcurrency().value()).isEqualTo(6);
                assertThat(concurrency.queueCapacity().value()).isEqualTo(24);
                assertThat(concurrency.concurrencyOf(new TargetId("alpha")).value()).isEqualTo(3);
                assertThat(concurrency.queueCapacityOf(new TargetId("alpha")).value()).isEqualTo(10);

                assertThat(ctx.getBean(ApprovalPolicy.class).requestCapacity().value()).isEqualTo(42);
                assertThat(ctx.getBean(ConfiguredTargets.class).entries()).hasSize(1);
                assertThat(ctx.getBean(TargetSource.class).lookup(new TargetId("alpha"))).isInstanceOf(TargetLookup.Found.class);
                assertThat(ctx.getBean(TargetSource.class).lookup(new TargetId("missing"))).isInstanceOf(TargetLookup.NotRegistered.class);

                assertThat(ctx.getBean(AuditLog.class)).isNotNull();
                assertThat(ctx.getBean(RefusalStreakLog.class)).isNotNull();

                SecretResolver resolver = ctx.getBean(SecretResolver.class);
                assertThat(resolver.resolve(SecretReference.parse("secret://file/api-key"))).isEqualTo(SecretValue.of("my-secret-key"));

                ExitCodeRestartRequester requester = ctx.getBean(ExitCodeRestartRequester.class);
                assertThat(requester.supervisor()).isEqualTo(SupervisorKind.SYSTEMD);
                RestartGate gate = ctx.getBean(RestartGate.class);
                assertThat(gate.isIdle()).isTrue();
                io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore maintenance = ctx.getBean(io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore.class);
                maintenance.reserve(java.time.Instant.parse("2026-11-30T00:00:00Z"));
                assertThat(gate.isIdle()).isFalse();
                assertThat(gate.activeBlockers()).contains("maintenance");
                PortalLifecycle lifecycle = ctx.getBean(PortalLifecycle.class);
                assertThat(lifecycle.requestRestart(io.github.jaeseongs95.opermand.server.lifecycle.RestartReason.ADMIN_REQUEST))
                    .isInstanceOf(io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome.Refused.class);
                maintenance.release();
                assertThat(gate.isIdle()).isTrue();
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1146")
    @Test
    @DisplayName("Fails startup cleanly when BRIDGE_DATA_DIR or BRIDGE_CONFIG_PATH is missing, or when a target references an unknown or cyclic jump profile")
    void failsWhenRequiredPathsOrProfilesAreInvalid(@TempDir Path root) throws Exception {
        runner().run(ctx -> assertThat(ctx).hasFailed());

        runner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of("BRIDGE_DATA_DIR", root.resolve("data").toString()))))
            .run(ctx -> assertThat(ctx).hasFailed());

        Path cyclicProfiles = Files.writeString(root.resolve("cyclic.toml"), """
            [[profiles]]
            name = "j1"
            host = "j1.example"
            port = 22
            user = "ops"
            auth = "password"
            via = "j2"
            trustedHostKey = "%s"
            readOnly = true

            [[profiles]]
            name = "j2"
            host = "j2.example"
            port = 22
            user = "ops"
            auth = "password"
            via = "j1"
            trustedHostKey = "%s"
            readOnly = false
            """.formatted(FINGERPRINT, FINGERPRINT), StandardCharsets.UTF_8);

        runner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                    "BRIDGE_DATA_DIR", root.resolve("data-cyc").toString(),
                    "BRIDGE_CONFIG_PATH", cyclicProfiles.toString(),
                    "BRIDGE_TARGETS", "[{\"id\":\"cyc\",\"readProfile\":\"j1\",\"writeProfile\":\"j2\"}]"
                ))))
            .run(ctx -> assertThat(ctx).hasFailed());

        runner()
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                    "BRIDGE_DATA_DIR", root.resolve("data-unk").toString(),
                    "BRIDGE_CONFIG_PATH", cyclicProfiles.toString(),
                    "BRIDGE_TARGETS", "[{\"id\":\"unk\",\"readProfile\":\"missing_ro\",\"writeProfile\":\"j2\"}]"
                ))))
            .run(ctx -> assertThat(ctx).hasFailed());
    }

    private static Map<String, Object> buildTestEnvMap(Path dataDir, Path profiles, Path secretDir) {
        String targetsJson = "[{\"id\":\"alpha\",\"displayName\":\"Alpha\",\"readProfile\":\"app_ro\",\"writeProfile\":\"app_rw\",\"queueCapacity\":10,\"maxConcurrency\":3}]";
        Map<String, Object> envMap = new LinkedHashMap<>();
        envMap.put("BRIDGE_DATA_DIR", dataDir.toString());
        envMap.put("BRIDGE_CONFIG_PATH", profiles.toString());
        envMap.put("BRIDGE_HOST_KEY_MODE", "strict");
        envMap.put("BRIDGE_REQUEST_CAPACITY", "42");
        envMap.put("BRIDGE_QUEUE_CAPACITY", "24");
        envMap.put("BRIDGE_MAX_CONCURRENCY", "6");
        envMap.put("BRIDGE_TRANSFER_MAX_BYTES", "2097152");
        envMap.put("BRIDGE_TRANSFER_BUDGET_BYTES", "8388608");
        envMap.put("BRIDGE_SECRET_STORE_DIR", secretDir.toString());
        envMap.put("BRIDGE_TARGETS", targetsJson);
        envMap.put("INVOCATION_ID", "systemd-test-invocation");
        return envMap;
    }
}
