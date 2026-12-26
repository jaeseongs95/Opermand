package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ReleaseReason;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.target.ProfileMode;
import io.github.jaeseongs95.opermand.app.target.TargetManagementPort;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.server.config.SecretEnvFileLoader;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.SessionProbeController;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class PortalServerLifecycleAndGateIntegrationTest {

    private static final String MCP_TOKEN = "mcp-lifecycle-test-tok";
    private static final String ADMIN_TOKEN = "adm-lifecycle-test-tok";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";

    private static final String PROFILES_TOML = """
        [[profiles]]
        name = "ro"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true

        [[profiles]]
        name = "rw"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    @Configuration(proxyBeanMethods = false)
    static class FailAdminStartupConfig {
        @PostConstruct
        void fail() {
            throw new IllegalStateException("Simulated admin child context startup failure");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0997")
    @Test
    @DisplayName("resolveFailureDataDir honors CLI args, base environment, and opermand.secret-env-file")
    void resolvesFailureDataDirAcrossSources(@TempDir Path root) throws Exception {
        Path cliDir = root.resolve("cli-data");
        assertThat(PortalServerApplication.resolveFailureDataDir(
            new String[] {"--opermand.windows-service=true", "--bridge.data.dir=" + cliDir},
            new MockEnvironment()
        )).isEqualTo(cliDir);

        Path secretDir = root.resolve("secret-data");
        Path secretEnv = PrivateFileVault.defaultVault().createNewOwnerOnly(
            root.resolve("secrets.env"),
            ("BRIDGE_DATA_DIR=" + secretDir + "\n").getBytes(StandardCharsets.UTF_8)
        );
        MockEnvironment envWithSecret = new MockEnvironment()
            .withProperty(SecretEnvFileLoader.FILE_PROPERTY, secretEnv.toString());
        assertThat(PortalServerApplication.resolveFailureDataDir(new String[0], envWithSecret)).isEqualTo(secretDir);

        // CLI overrides base env
        Path upperCliDir = root.resolve("upper-cli");
        assertThat(PortalServerApplication.resolveFailureDataDir(
            new String[] {"--BRIDGE_DATA_DIR=" + upperCliDir},
            envWithSecret
        )).isEqualTo(upperCliDir);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0998")
    @Test
    @DisplayName("child web context startup failure keeps pending rollback marker intact and rolls back with exit code 75")
    void childContextFailurePreservesPendingMarkerForRollback(@TempDir Path root) throws Exception {
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);
        Path targetEnv = root.resolve("opermand.env");
        Path backupEnv = root.resolve("opermand.env.bak");
        PrivateFileVault vault = PrivateFileVault.defaultVault();
        vault.createNewOwnerOnly(targetEnv, "BRIDGE_DISPLAY_NAME=Broken\n".getBytes(StandardCharsets.UTF_8));
        vault.createNewOwnerOnly(backupEnv, "BRIDGE_DISPLAY_NAME=KnownGood\n".getBytes(StandardCharsets.UTF_8));

        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        guard.writePending(targetEnv, backupEnv);
        assertThat(guard.hasPending()).isTrue();

        Map<String, Object> parentProps = baseProps(dataDir, profiles, "jdbc:h2:mem:child_fail_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        parentProps.put("bridge.targets", "[{\"id\":\"t1\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"linux\"}]");

        PortalServerApplication app = new PortalServerApplication();
        RuntimeException failure = org.assertj.core.api.Assertions.catchThrowableOfType(
            RuntimeException.class,
            () -> {
                try (PortalServerApplication.RunningPortal unexpected = app.start(
                    new String[0],
                    parentProps,
                    Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                    Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                    new Class<?>[0],
                    new Class<?>[] {FailAdminStartupConfig.class}
                )) {
                    org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
                }
            }
        );
        assertThat(failure).isNotNull();
        assertThat(guard.hasPending()).isTrue();

        int exitCode = app.resolveStartupFailureExitCode(dataDir, failure);
        assertThat(exitCode).isEqualTo(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
        assertThat(Files.readString(targetEnv, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_DISPLAY_NAME=KnownGood\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0999")
    @Test
    @DisplayName("RestartGate blocks on maintenance, operations, desktop_leases, and artifacts; SessionProbeController reflects dynamic & DB-persisted multiTarget")
    void restartBlockersAndDynamicMultiTargetIntegration(@TempDir Path root) throws Exception {
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);
        String jdbcUrl = "jdbc:h2:file:" + dataDir.resolve("portal-it").toString().replace('\\', '/') + ";DB_CLOSE_DELAY=-1";

        Map<String, Object> firstProps = baseProps(dataDir, profiles, jdbcUrl);
        firstProps.put("bridge.targets", "[{\"id\":\"t1\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"linux\"}]");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            firstProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0)
        )) {
            RestartGate gate = portal.parent().getBean(RestartGate.class);
            assertThat(gate.isIdle()).isTrue();

            // 1. maintenance blocker
            MaintenanceStore maintenance = portal.parent().getBean(MaintenanceStore.class);
            maintenance.reserve(Instant.parse("2026-12-08T00:00:00Z"));
            assertThat(gate.activeBlockers()).containsExactly("maintenance");
            maintenance.release();
            assertThat(gate.isIdle()).isTrue();

            // 2. operations blocker
            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            Digester digester = portal.parent().getBean(Digester.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            TargetId t1Id = portal.parent().getBean(ConfiguredTargets.class).entries().getFirst().id();
            ResolvedTarget resolvedT1 = ((TargetLookup.Found) targetSource.lookup(t1Id)).target();
            Operation op = intake.submit(NewOperation.of(
                digester,
                new RequestKey("gate-operation-0001"),
                new OwnerId("owner"),
                resolvedT1.target().id(),
                resolvedT1.revision(),
                resolvedT1.target().writeProfile(),
                new CommandInput(new CommandText("echo hi"), new Utf8Text(""), new Utf8Text("")),
                new ConflictKey.None(),
                new Deadline.None()
            ));
            assertThat(gate.activeBlockers()).contains("operations");
            intake.deny(op.id());
            assertThat(gate.activeBlockers()).doesNotContain("operations");

            // 3. desktop_leases blocker
            DesktopLeaseStore leases = portal.parent().getBean(DesktopLeaseStore.class);
            Instant now = Instant.parse("2026-12-08T01:00:00Z");
            leases.insert(new DesktopLeaseRecord(
                "lease-1",
                new RequestKey("lease-request-key-0001"),
                digester.digest("d".getBytes(StandardCharsets.UTF_8)),
                resolvedT1.target().id(),
                resolvedT1.revision(),
                DesktopLeaseBackend.RFB,
                1L,
                DesktopLeaseState.OPEN,
                now,
                now.plusSeconds(300),
                null,
                1L
            ));
            assertThat(gate.activeBlockers()).contains("desktop_leases");
            assertThat(leases.closeIfOpen("lease-1", 1L, now.plusSeconds(5))).isTrue();
            assertThat(gate.activeBlockers()).doesNotContain("desktop_leases");

            // 4. artifacts blocker
            ArtifactRegistry artifacts = portal.parent().getBean(ArtifactRegistry.class);
            ArtifactPayloadStore payloads = portal.parent().getBean(ArtifactPayloadStore.class);
            ArtifactReservation res = artifacts.reserve(
                new ArtifactSpec(
                    ArtifactDirection.UPLOAD,
                    new FileName("file.bin"),
                    4L,
                    new ArtifactOrigin.Transfer(),
                    new ArtifactDestination.Assigned(new PosixRemotePath("/tmp/file.bin"), t1Id, resolvedT1.revision(), BindingKind.BOUND),
                    OverwriteMode.REPLACE,
                    Elevation.NONE,
                    UploadProtocol.MCP_JSON_V1,
                    ArtifactRetention.RELEASABLE,
                    java.time.Duration.ofMinutes(10)
                ),
                now,
                DiskCheck.measure(payloads::usable)
            );
            ArtifactId aid = ((ArtifactReservation.Reserved) res).id();
            assertThat(gate.activeBlockers()).contains("artifacts");
            artifacts.beginDelete(aid);
            artifacts.release(aid, ReleaseReason.ABANDONED);
            assertThat(gate.isIdle()).isTrue();

            // 5. Dynamic multiTarget across live attach and restart with BRIDGE_TARGETS=[]
            SessionProbeController probe = portal.admin().getBean(SessionProbeController.class);
            BrowserSessionAdapter sessionAdapter = portal.admin().getBean(BrowserSessionAdapter.class);
            assertThat(probeAuthenticatedMultiTarget(probe, sessionAdapter)).isFalse();

            TargetManagementPort targetsPort = portal.parent().getBean(TargetManagementPort.class);
            targetsPort.attach(new TargetManagementPort.AttachTargetCommand(
                targetsPort.list().version(),
                "t2",
                "Target Two",
                TargetOs.LINUX,
                true,
                ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, AuthMethod.PASSWORD, null, null, false, null, false,
                null, null, null,
                "ro", "rw",
                null, null, null, null, null, null
            ), "owner");
            assertThat(probeAuthenticatedMultiTarget(probe, sessionAdapter)).isTrue();
        }

        // Restart against persisted DB with BRIDGE_TARGETS=[] -> multiTarget remains true from DB targets
        Map<String, Object> rebootProps = baseProps(dataDir, profiles, jdbcUrl);
        rebootProps.put("bridge.targets", "[]");
        try (PortalServerApplication.RunningPortal portal2 = app.start(
            new String[0],
            rebootProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0)
        )) {
            SessionProbeController probe2 = portal2.admin().getBean(SessionProbeController.class);
            BrowserSessionAdapter adapter2 = portal2.admin().getBean(BrowserSessionAdapter.class);
            assertThat(probeAuthenticatedMultiTarget(probe2, adapter2)).isTrue();
        }
    }

    private static Boolean probeAuthenticatedMultiTarget(SessionProbeController controller, BrowserSessionAdapter adapter) {
        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, Instant.now());
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/session");
        req.setSession(session);
        var auth = new TestingAuthenticationToken("owner", null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        auth.setAuthenticated(true);
        return controller.probe(req, auth).multiTarget();
    }

    private static Map<String, Object> baseProps(Path dataDir, Path profiles, String jdbcUrl) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("spring.datasource.url", jdbcUrl);
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }
}
