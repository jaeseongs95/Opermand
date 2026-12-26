package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopActionOutcome;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopAdminHandler;
import io.github.jaeseongs95.opermand.desktop.runtime.RemoteManagedXvncEndpointResolver;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopBlockerWire;
import io.github.jaeseongs95.opermand.domain.contract.DesktopReadinessStateWire;
import io.github.jaeseongs95.opermand.domain.contract.DesktopSessionStateWire;
import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.contract.GuiLifecycleWire;
import io.github.jaeseongs95.opermand.domain.contract.InputReceipt;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopBlocker;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopGeneration;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopOsSessionId;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopSessionRef;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopState;
import io.github.jaeseongs95.opermand.domain.desktop.LockState;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminController;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminPort;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class DesktopMcpRuntimeIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final String MCP_TOKEN = "desktop-mcp-runtime-token-1234567890";
    private static final String ADMIN_TOKEN = "desktop-admin-runtime-token-12345678";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] SAMPLE_PNG = new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};

    @VeridgerCase("SSH_PORTAL-TC-INT-0994")
    @Test
    @DisplayName("DesktopMcpBridge maps RFB and Xvnc lifecycle, readiness states, blockers, teardowns, and failures")
    void desktopMcpBridgeCoversAllMappingsAndErrors(@TempDir Path tempDir) {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        Digester digester = new Sha256Digester();
        DesktopFailureClassifier classifier = new DesktopFailureClassifier();

        ResolvedTarget rfbTarget = resolvedTarget("linux-rfb", new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard()), digester);
        ResolvedTarget xvncTarget = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()), digester);
        TargetSource targetSource = id -> {
            if (id.equals(rfbTarget.target().id())) {
                return new TargetLookup.Found(rfbTarget);
            }
            if (id.equals(xvncTarget.target().id())) {
                return new TargetLookup.Found(xvncTarget);
            }
            return new TargetLookup.NotRegistered(id);
        };

        AtomicReference<CleanupState> forwardReleaseState = new AtomicReference<>(CleanupState.COMPLETE);
        AtomicReference<DesktopReadiness> currentReadiness = new AtomicReference<>(DesktopReadiness.transportReady(T0));

        RfbClientPort fakeRfb = new RfbClientPort() {
            private boolean closed;

            @Override
            public DesktopFrame observe(Duration timeout) {
                return new DesktopFrame(800, 600, 1L, SAMPLE_PNG);
            }

            @Override
            public void sendInput(DesktopActions actions) {
                // No-op stub.
            }

            @Override
            public boolean releaseHeldInputs() {
                return true;
            }

            @Override
            public DesktopReadiness readState(Instant observedAt) {
                return currentReadiness.get();
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public void close() {
                closed = true;
            }
        };

        DesktopRuntimeSettings settings = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 4, 4, 4_194_304, true, tempDir
        );
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock),
            targetSource,
            (req, ctrl) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    return forwardReleaseState.get();
                }
            }),
            (h, p, o, c) -> fakeRfb,
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tempDir, classifier, path -> new X11PreflightCheck.ModeResult.PosixMode(0x3FF)),
            classifier, digester, clock, settings,
            (target, sessionId, cancel) -> 5912
        );

        DesktopMcpPort port = new DesktopWebBridgeConfiguration().desktopMcpPort(coordinator);
        OwnerId owner = new OwnerId("owner");
        OwnerId otherOwner = new OwnerId("other-owner");

        // 1. RFB session: open -> status across all readiness states -> observe -> input -> status with receipt -> close (PRESERVED)
        SessionData opened = port.open(owner, rfbTarget.target().id(), rfbTarget.revision(), new RequestKey("op-mcp-rfb-000000001"));
        assertThat(opened.lifecycle()).isEqualTo(GuiLifecycleWire.ATTACHED);
        assertThat(opened.readiness().state()).isEqualTo(DesktopReadinessStateWire.TRANSPORT_READY);
        assertThat(opened.readiness().locked()).isNull();
        assertThat(opened.readiness().blockers()).containsExactly(DesktopBlockerWire.DESKTOP_SESSION_BINDING_UNVERIFIED);

        String genHex = digester.digestUtf8("gen-1").hex();
        String resGenHex = digester.digestUtf8("res-1").hex();
        currentReadiness.set(new DesktopReadiness(
            DesktopState.DESKTOP_READY, T0,
            new DesktopGeneration.GenerationHex(genHex),
            new DesktopOsSessionId.OsSessionNumber(42L),
            LockState.UNLOCKED,
            true, true, true, true, false,
            List.of(),
            new DesktopSessionRef.SessionRefName("session:42"),
            new DesktopGeneration.GenerationHex(resGenHex)
        ));
        SessionData readyStatus = port.status(owner, opened.sessionId(), opened.epoch());
        assertThat(readyStatus.readiness().state()).isEqualTo(DesktopReadinessStateWire.DESKTOP_READY);
        assertThat(readyStatus.readiness().generation()).isEqualTo(genHex);
        assertThat(readyStatus.readiness().resourceGeneration()).isEqualTo(resGenHex);
        assertThat(readyStatus.readiness().sessionRef()).isEqualTo("session:42");
        assertThat(readyStatus.readiness().osSessionId()).isEqualTo(42L);
        assertThat(readyStatus.readiness().locked()).isFalse();

        currentReadiness.set(new DesktopReadiness(
            DesktopState.AUTH_REQUIRED, T0,
            new DesktopGeneration.NoGeneration(), new DesktopOsSessionId.NoOsSessionId(), LockState.LOCKED,
            false, false, false, false, true,
            List.of(
                DesktopBlocker.DESKTOP_AUTH_REQUIRED,
                DesktopBlocker.DESKTOP_SESSION_QUERY_FAILED,
                DesktopBlocker.DESKTOP_SESSION_QUERY_UNSUPPORTED,
                DesktopBlocker.DESKTOP_AUTH_BROKER_UNAVAILABLE
            ),
            new DesktopSessionRef.NoSessionRef(), new DesktopGeneration.NoGeneration()
        ));
        SessionData authStatus = port.status(owner, opened.sessionId(), opened.epoch());
        assertThat(authStatus.readiness().state()).isEqualTo(DesktopReadinessStateWire.AUTH_REQUIRED);
        assertThat(authStatus.readiness().locked()).isTrue();
        assertThat(authStatus.readiness().blockers()).containsExactly(
            DesktopBlockerWire.DESKTOP_AUTH_REQUIRED,
            DesktopBlockerWire.DESKTOP_SESSION_QUERY_FAILED,
            DesktopBlockerWire.DESKTOP_SESSION_QUERY_UNSUPPORTED,
            DesktopBlockerWire.DESKTOP_AUTH_BROKER_UNAVAILABLE
        );

        currentReadiness.set(new DesktopReadiness(
            DesktopState.CAPTURE_UNAVAILABLE, T0,
            new DesktopGeneration.NoGeneration(), new DesktopOsSessionId.NoOsSessionId(), LockState.UNKNOWN,
            false, false, false, false, false,
            List.of(DesktopBlocker.DESKTOP_CAPTURE_UNAVAILABLE),
            new DesktopSessionRef.NoSessionRef(), new DesktopGeneration.NoGeneration()
        ));
        DesktopMcpPort.ObservedFrame observed = port.observe(owner, opened.sessionId(), opened.epoch());
        assertThat(observed.pngBytes()).containsExactly(SAMPLE_PNG);
        assertThat(observed.frame().readiness().state()).isEqualTo(DesktopReadinessStateWire.CAPTURE_UNAVAILABLE);
        assertThat(observed.frame().readiness().blockers()).containsExactly(DesktopBlockerWire.DESKTOP_CAPTURE_UNAVAILABLE);
        assertThat(observed.frame().imageContentIndex()).isEqualTo(FrameData.IMAGE_CONTENT_INDEX);

        InputReceipt receipt = port.input(
            owner, opened.sessionId(), opened.epoch(),
            observed.frame().frameId(), observed.frame().geometryRevision(),
            1L, "rk-mcp-1", new DesktopActions(List.of(new DesktopAction.TextAction("hi")))
        );
        assertThat(receipt.sequence()).isEqualTo(1L);
        assertThat(receipt.state()).isEqualTo(InputReceipt.SENT);

        SessionData afterInput = port.status(owner, opened.sessionId(), opened.epoch());
        assertThat(afterInput.nextInputSequence()).isEqualTo(2L);
        assertThat(afterInput.lastInputReceipt()).isEqualTo(receipt);

        // Owner isolation across status/observe/input/close
        assertThatThrownBy(() -> port.status(otherOwner, opened.sessionId(), opened.epoch()))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> port.observe(otherOwner, opened.sessionId(), opened.epoch()))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> port.input(otherOwner, opened.sessionId(), opened.epoch(),
            observed.frame().frameId(), 1L, 2L, "rk-other", new DesktopActions(List.of(new DesktopAction.KeyAction(65, true)))))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> port.close(otherOwner, opened.sessionId(), opened.epoch()))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        CloseData rfbClosed = port.close(owner, opened.sessionId(), opened.epoch());
        assertThat(rfbClosed.closed()).isTrue();
        assertThat(rfbClosed.releaseSent()).isTrue();
        assertThat(rfbClosed.logout()).isFalse();
        assertThat(rfbClosed.sessionState()).isEqualTo(DesktopSessionStateWire.PRESERVED);
        assertThat(rfbClosed.cleanupError()).isNull();

        // 2. Xvnc session clean close -> TERMINATED, and incomplete forward cleanup -> UNKNOWN
        currentReadiness.set(DesktopReadiness.transportReady(T0));
        SessionData xvnc1 = port.open(owner, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-mcp-xvnc-00000001"));
        assertThat(xvnc1.lifecycle()).isEqualTo(GuiLifecycleWire.MANAGED);
        CloseData xvncClosed = port.close(owner, xvnc1.sessionId(), xvnc1.epoch());
        assertThat(xvncClosed.sessionState()).isEqualTo(DesktopSessionStateWire.TERMINATED);

        forwardReleaseState.set(CleanupState.INCOMPLETE);
        SessionData xvnc2 = port.open(owner, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-mcp-xvnc-00000002"));
        CloseData partialClose = port.close(owner, xvnc2.sessionId(), xvnc2.epoch());
        assertThat(partialClose.sessionState()).isEqualTo(DesktopSessionStateWire.UNKNOWN);
        assertThat(partialClose.cleanupError()).isEqualTo("DESKTOP_TUNNEL_CLEANUP_UNKNOWN");

        // 3. Open failure translates DesktopFailureException -> RequestRefusedException
        assertThatThrownBy(() -> port.open(owner, new TargetId("unknown"), rfbTarget.revision(), new RequestKey("op-mcp-unknown-00001")))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        coordinator.closeAll();
    }

    private static DesktopSessionCoordinator createStubCoordinator(
        DesktopLeaseService leaseService,
        TargetSource targetSource,
        DesktopFailureClassifier classifier,
        Digester digester,
        Clock clock,
        DesktopRuntimeSettings settings
    ) {
        return new DesktopSessionCoordinator(
            leaseService,
            targetSource,
            (req, ctrl) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            }),
            (h, p, o, c) -> createStubRfb(),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(settings.preflightTmpDir(), classifier, path -> new X11PreflightCheck.ModeResult.PosixMode(0x3FF)),
            classifier, digester, clock, settings
        );
    }

    private static RfbClientPort createStubRfb() {
        return new RfbClientPort() {
            private boolean closed;

            @Override
            public DesktopFrame observe(Duration timeout) {
                return new DesktopFrame(640, 480, 1L, SAMPLE_PNG);
            }

            @Override
            public void sendInput(DesktopActions actions) {
                // No-op stub.
            }

            @Override
            public boolean releaseHeldInputs() {
                return true;
            }

            @Override
            public DesktopReadiness readState(Instant observedAt) {
                return DesktopReadiness.transportReady(observedAt);
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public void close() {
                closed = true;
            }
        };
    }

    @Configuration(proxyBeanMethods = false)
    static class StubLiveDesktopMcpConfig {
        @Bean
        @Primary
        DesktopMcpPort stubLiveDesktopMcpPort(
            ObjectProvider<DesktopLeaseService> leaseService,
            ObjectProvider<TargetSource> targetSource,
            ObjectProvider<DesktopFailureClassifier> classifier,
            ObjectProvider<Digester> digester,
            ObjectProvider<Clock> clock,
            ObjectProvider<DesktopRuntimeSettings> settings
        ) {
            return new DesktopMcpBridge(createStubCoordinator(
                leaseService.getObject(), targetSource.getObject(), classifier.getObject(),
                digester.getObject(), clock.getObject(), settings.getObject()
            ));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class StubLiveDesktopAdminConfig {
        @Bean
        @Primary
        DesktopAdminPort stubLiveDesktopAdminPort(
            ObjectProvider<DesktopLeaseService> leaseService,
            ObjectProvider<TargetSource> targetSource,
            ObjectProvider<DesktopFailureClassifier> classifier,
            ObjectProvider<Digester> digester,
            ObjectProvider<Clock> clock,
            ObjectProvider<DesktopRuntimeSettings> settings,
            ObjectProvider<JsonMapper> jsonMapper
        ) {
            DesktopFailureClassifier resolvedClassifier = classifier.getObject();
            DesktopAdminHandler handler = new DesktopAdminHandler(
                createStubCoordinator(
                    leaseService.getObject(), targetSource.getObject(), resolvedClassifier,
                    digester.getObject(), clock.getObject(), settings.getObject()
                ),
                resolvedClassifier,
                jsonMapper.getObject()
            );
            return (action, payload, derivedOwnerId) -> {
                DesktopActionOutcome out = handler.handle(action, payload, derivedOwnerId);
                return new DesktopAdminPort.DesktopActionView(
                    out.action(),
                    out.sessionId(),
                    out.epoch(),
                    out.state().wire(),
                    out.targetId(),
                    out.targetRevision(),
                    out.expiresAt(),
                    out.detail()
                );
            };
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0995")
    @Test
    @DisplayName("PortalServerApplication with opermand.desktop.enabled=true wires DesktopAssembly, RemoteManagedXvncEndpointResolver, and all five MCP desktop tools over Streamable HTTP")
    void portalServerWiresDesktopRuntimeAndExecutesMcpDesktopToolsEndToEnd(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), """
            [[profiles]]
            name = "desk_ro"
            host = "desk.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true

            [[profiles]]
            name = "desk_rw"
            host = "desk.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = false
            """, StandardCharsets.UTF_8);

        String targetsJson = """
            [
              {
                "id": "default",
                "displayName": "Linux Desktop",
                "readProfile": "desk_ro",
                "writeProfile": "desk_rw",
                "os": "linux",
                "desktop": { "backend": "rfb", "enabled": true, "port": 5901, "width": 1280, "height": 720 }
              }
            ]
            """;

        Map<String, Object> parentProps = new LinkedHashMap<>();
        parentProps.put("bridge.data.dir", dataDir.toString());
        parentProps.put("bridge.config.path", profiles.toString());
        parentProps.put("bridge.mcp.token", MCP_TOKEN);
        parentProps.put("bridge.admin.token", ADMIN_TOKEN);
        parentProps.put("bridge.admin.origin", ADMIN_ORIGIN);
        parentProps.put("bridge.admin.auth.mode", "token");
        parentProps.put("bridge.targets", targetsJson);
        parentProps.put("opermand.desktop.enabled", "true");
        parentProps.put("spring.datasource.url", "jdbc:h2:mem:desktop_mcp_e2e_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        parentProps.put("spring.datasource.username", "sa");
        parentProps.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            parentProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[] {StubLiveDesktopMcpConfig.class},
            new Class<?>[] {StubLiveDesktopAdminConfig.class}
        )) {
            // Parent context owns the single shared DesktopSessionCoordinator, live RemoteManagedXvncEndpointResolver, and both ports
            assertThat(portal.parent().getBeansOfType(DesktopSessionCoordinator.class)).hasSize(1);
            assertThat(portal.parent().getBean(DesktopSessionCoordinator.ManagedXvncEndpointResolver.class))
                .isInstanceOf(RemoteManagedXvncEndpointResolver.class);
            assertThat(portal.parent().getBeansOfType(DesktopMcpPort.class)).hasSize(1);
            assertThat(portal.parent().getBeansOfType(DesktopAdminPort.class)).hasSize(1);
            assertThat(portal.admin().getBeansOfType(DesktopAdminController.class)).hasSize(1);

            // End-to-end Streamable HTTP calls for all five MCP desktop tools
            McpHttpClient mcp = new McpHttpClient("http://127.0.0.1:" + portal.mcpPort());
            mcp.initialize();

            JsonNode targetsEnv = mcp.callTool("targets", Map.of()).path("structuredContent");
            String rev = targetsEnv.path("data").path("targets").get(0).path("revision").asString();

            JsonNode openRes = mcp.callTool("desktop-open", Map.of(
                "target", "default", "expectedTargetRevision", rev, "operationKey", "desktop-e2e-open-0001"
            ));
            assertThat(openRes.path("isError").asBoolean(false)).isFalse();
            JsonNode openData = openRes.path("structuredContent").path("data");
            String sessionId = openData.path("sessionId").asString();
            long epoch = openData.path("epoch").asLong();
            assertThat(openData.path("lifecycle").asString()).isEqualTo("attached");

            JsonNode statusRes = mcp.callTool("desktop-status", Map.of("sessionId", sessionId, "epoch", epoch));
            assertThat(statusRes.path("isError").asBoolean(false)).isFalse();
            assertThat(statusRes.path("structuredContent").path("data").path("nextInputSequence").asLong()).isEqualTo(1L);

            JsonNode observeRes = mcp.callTool("desktop-observe", Map.of("sessionId", sessionId, "epoch", epoch));
            assertThat(observeRes.path("isError").asBoolean(false)).isFalse();
            assertThat(observeRes.path("content")).hasSize(2);
            JsonNode frameData = observeRes.path("structuredContent").path("data");
            assertThat(frameData.path("width").asInt()).isEqualTo(640);
            assertThat(frameData.path("height").asInt()).isEqualTo(480);
            assertThat(frameData.path("imageContentIndex").asInt()).isEqualTo(1);
            JsonNode imageContent = observeRes.path("content").get(1);
            assertThat(imageContent.path("type").asString()).isEqualTo("image");
            assertThat(imageContent.path("mimeType").asString()).isEqualTo("image/png");
            assertThat(Base64.getDecoder().decode(imageContent.path("data").asString())).containsExactly(SAMPLE_PNG);

            JsonNode inputRes = mcp.callTool("desktop-input", Map.of(
                "sessionId", sessionId,
                "epoch", epoch,
                "frameId", frameData.path("frameId").asString(),
                "geometryRevision", frameData.path("geometryRevision").asLong(),
                "sequence", 1,
                "requestKey", "e2e-input-1",
                "actions", List.of(
                    Map.of("type", "pointer", "x", 10, "y", 20, "buttons", 1),
                    Map.of("type", "text", "text", "ok")
                )
            ));
            assertThat(inputRes.path("isError").asBoolean(false)).isFalse();
            assertThat(inputRes.path("structuredContent").path("data").path("state").asString()).isEqualTo("sent");

            JsonNode closeRes = mcp.callTool("desktop-close", Map.of("sessionId", sessionId, "epoch", epoch));
            assertThat(closeRes.path("isError").asBoolean(false)).isFalse();
            JsonNode closeData = closeRes.path("structuredContent").path("data");
            assertThat(closeData.path("closed").asBoolean()).isTrue();
            assertThat(closeData.path("releaseSent").asBoolean()).isTrue();
            assertThat(closeData.path("logout").asBoolean()).isFalse();
            assertThat(closeData.path("sessionState").asString()).isEqualTo("preserved");

            // End-to-end Admin HTTP contract across all 6 /api/desktop/* endpoints against the live admin server
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            String adminOpenBody = postAdminDesktop(adminHttp, "open", Map.of(
                "target", "default",
                "expectedTargetRevision", rev
            ));
            JsonNode adminOpen = JSON.readTree(adminOpenBody);
            String adminSessId = adminOpen.path("sessionId").asString();
            long adminEpoch = adminOpen.path("epoch").asLong();
            assertThat(adminOpen.path("action").asString()).isEqualTo("open");
            assertThat(adminOpen.path("state").asString()).isEqualTo("open");

            JsonNode adminStatus = JSON.readTree(postAdminDesktop(adminHttp, "status", Map.of(
                "sessionId", adminSessId,
                "epoch", adminEpoch
            )));
            assertThat(adminStatus.path("action").asString()).isEqualTo("status");
            assertThat(adminStatus.path("detail").asString()).isEqualTo("transport_ready");

            JsonNode adminObserve = JSON.readTree(postAdminDesktop(adminHttp, "observe", Map.of(
                "sessionId", adminSessId,
                "epoch", adminEpoch
            )));
            assertThat(adminObserve.path("action").asString()).isEqualTo("observe");
            JsonNode adminFrame = JSON.readTree(adminObserve.path("detail").asString());
            String adminFrameId = adminFrame.path("frameId").asString();
            long adminGeomRev = adminFrame.path("geometryRevision").asLong();
            assertThat(adminFrame.path("width").asInt()).isEqualTo(640);
            assertThat(adminFrame.path("height").asInt()).isEqualTo(480);

            JsonNode adminInput = JSON.readTree(postAdminDesktop(adminHttp, "input", Map.of(
                "sessionId", adminSessId,
                "epoch", adminEpoch,
                "frameId", adminFrameId,
                "geometryRevision", adminGeomRev,
                "sequence", 1,
                "requestKey", "admin-e2e-input-1",
                "actions", List.of(Map.of("type", "text", "text", "ok"))
            )));
            assertThat(adminInput.path("action").asString()).isEqualTo("input");
            assertThat(JSON.readTree(adminInput.path("detail").asString()).path("state").asString()).isEqualTo("sent");

            JsonNode adminAuth = JSON.readTree(postAdminDesktop(adminHttp, "authenticate", Map.of(
                "sessionId", adminSessId,
                "epoch", adminEpoch,
                "frameId", adminFrameId,
                "geometryRevision", adminGeomRev,
                "sequence", 2,
                "requestKey", "admin-e2e-sas-2",
                "action", "sas",
                "confirmed", true
            )));
            assertThat(adminAuth.path("action").asString()).isEqualTo("authenticate");
            assertThat(JSON.readTree(adminAuth.path("detail").asString()).path("state").asString()).isEqualTo("sent");

            JsonNode adminClose = JSON.readTree(postAdminDesktop(adminHttp, "close", Map.of(
                "sessionId", adminSessId,
                "epoch", adminEpoch
            )));
            assertThat(adminClose.path("action").asString()).isEqualTo("close");
            assertThat(adminClose.path("state").asString()).isEqualTo("closed");
        }
    }

    private static String postAdminDesktop(RestClient adminHttp, String action, Map<String, Object> body) {
        var response = adminHttp.post()
            .uri("/api/desktop/" + action)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .retrieve()
            .toEntity(String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private static ResolvedTarget resolvedTarget(String id, DesktopSettings desktop, Digester digester) {
        Target target = new Target(
            new TargetId(id), TargetDisplayName.of(id),
            new ProfileAlias("read"), new ProfileAlias("write"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), desktop
        );
        ConnectionProfile read = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY
        );
        ConnectionProfile write = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY
        );
        return ResolvedTarget.of(target, read, write, digester);
    }

    private static final class InMemoryLeaseStore implements DesktopLeaseStore {
        private final Map<String, DesktopLeaseRecord> bySession = new ConcurrentHashMap<>();

        @Override
        public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
            return bySession.values().stream().filter(r -> r.operationKey().equals(operationKey)).findFirst();
        }

        @Override
        public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
            return Optional.ofNullable(bySession.get(sessionId));
        }

        @Override
        public void insert(DesktopLeaseRecord record) {
            bySession.put(record.sessionId(), record);
        }

        @Override
        public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
            DesktopLeaseRecord current = bySession.get(sessionId);
            if (current == null || current.state() != DesktopLeaseState.OPEN || current.version() != expectedVersion) {
                return false;
            }
            bySession.put(sessionId, new DesktopLeaseRecord(
                current.sessionId(), current.operationKey(), current.inputDigest(), current.targetId(),
                current.targetRevision(), current.backend(), current.epoch(), DesktopLeaseState.CLOSED,
                current.openedAt(), current.expiresAt(), closedAt, current.version() + 1L
            ));
            return true;
        }

        @Override
        public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
            return false;
        }

        @Override
        public int expireAllOpen(Instant expiredAt) {
            return 0;
        }

        @Override
        public List<DesktopLeaseRecord> listOpen() {
            return List.of();
        }

        @Override
        public long countOpen() {
            return 0;
        }
    }

    private static final class McpHttpClient {
        private final RestClient client;
        private String sessionId;
        private int nextId = 1;

        McpHttpClient(String baseUrl) {
            this.client = RestClient.create(baseUrl);
        }

        void initialize() {
            var response = client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of(
                    "jsonrpc", "2.0",
                    "id", nextId++,
                    "method", "initialize",
                    "params", Map.of(
                        "protocolVersion", PROTOCOL_VERSION,
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "desktop-test-client", "version", "1.0.0")
                    )
                ))
                .retrieve()
                .toEntity(String.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            this.sessionId = response.getHeaders().getFirst("Mcp-Session-Id");
            assertThat(sessionId).isNotBlank();

            client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                .retrieve()
                .toBodilessEntity();
        }

        JsonNode callTool(String name, Map<String, Object> args) {
            var response = client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of(
                    "jsonrpc", "2.0",
                    "id", nextId++,
                    "method", "tools/call",
                    "params", Map.of("name", name, "arguments", args)
                ))
                .retrieve()
                .toEntity(String.class);
            String body = response.getBody();
            String jsonBody = body != null
                ? body.lines().filter(l -> l.startsWith("data:")).findFirst().map(l -> l.substring(5).trim()).orElse(body)
                : "{}";
            return JSON.readTree(jsonBody).path("result");
        }
    }
}
