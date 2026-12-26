package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopAdminHandler;
import io.github.jaeseongs95.opermand.desktop.runtime.RemoteManagedXvncEndpointResolver;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionSnapshot;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionState;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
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
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class DesktopAssemblyWiringTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final int MODE_1777 = 0x3FF;
    private final Digester digester = new Sha256Digester();
    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @VeridgerCase("SSH_PORTAL-TC-INT-1039")
    @Test
    @DisplayName("DesktopAssembly wires all beans cleanly in Spring ApplicationContextRunner")
    void springConfigurationWiresCleanly() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        DesktopLeaseService leaseService = new DesktopLeaseService(store, digester, clock);
        TargetSource targetSource = TargetLookup.NotRegistered::new;

        new ApplicationContextRunner()
            .withUserConfiguration(DesktopAssembly.class)
            .withBean(DesktopLeaseService.class, () -> leaseService)
            .withBean(TargetSource.class, () -> targetSource)
            .withBean(Digester.class, () -> digester)
            .withBean(Clock.class, () -> clock)
            .withBean(JsonMapper.class, () -> jsonMapper)
            .run(ctx -> {
                assertThat(ctx).hasNotFailed();
                assertThat(ctx).hasSingleBean(DesktopAssembly.class);
                assertThat(ctx).hasSingleBean(DesktopFailureClassifier.class);
                assertThat(ctx).hasSingleBean(X11PreflightCheck.class);
                assertThat(ctx).hasSingleBean(OwnedForwardRegistry.class);
                assertThat(ctx).hasSingleBean(DesktopSessionCoordinator.class);
                assertThat(ctx).hasSingleBean(DesktopAdminHandler.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1040")
    @Test
    @DisplayName("DesktopAssembly wires live RemoteManagedXvncEndpointResolver when RemoteExecutor exists and falls back cleanly without it")
    void springConfigurationWiresRemoteExecutorIntoXvncResolver(@TempDir Path tmpDir) {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ResolvedTarget xvncResolved = resolvedLinuxXvncTarget(new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        TargetSource targetSource = id -> id.equals(xvncResolved.target().id()) ? new TargetLookup.Found(xvncResolved) : new TargetLookup.NotRegistered(id);
        AtomicInteger forwardedPort = new AtomicInteger();

        RemoteExecutor executor = (_, sink, _) -> {
            sink.accept(new StreamFrame(StreamKind.STDOUT, "RFB_PORT=5921\n".getBytes(StandardCharsets.UTF_8)));
            return exitOkReport();
        };
        RemoteForwarder forwarder = (req, _) -> {
            forwardedPort.set(req.port());
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45921;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            });
        };
        RfbClientFactory rfbFactory = (_, _, _, _) -> new RfbClientPort() {
            @Override
            public DesktopFrame observe(Duration timeout) {
                return new DesktopFrame(640, 480, 1L, new byte[] {1, 2, 3});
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
                return false;
            }

            @Override
            public void close() {
                // No-op stub.
            }
        };

        new ApplicationContextRunner()
            .withUserConfiguration(DesktopAssembly.class)
            .withBean(DesktopLeaseService.class, () -> new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock))
            .withBean(TargetSource.class, () -> targetSource)
            .withBean(RemoteExecutor.class, () -> executor)
            .withBean(RemoteForwarder.class, () -> forwarder)
            .withBean(RfbClientFactory.class, () -> rfbFactory)
            .withBean(X11PreflightCheck.class, () -> new X11PreflightCheck(
                tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)))
            .withBean(Digester.class, () -> digester)
            .withBean(Clock.class, () -> clock)
            .withBean(JsonMapper.class, () -> jsonMapper)
            .withAllowBeanDefinitionOverriding(true)
            .run(ctx -> {
                assertThat(ctx).hasNotFailed();
                DesktopSessionCoordinator.ManagedXvncEndpointResolver resolver =
                    ctx.getBean(DesktopSessionCoordinator.ManagedXvncEndpointResolver.class);
                assertThat(resolver).isInstanceOf(RemoteManagedXvncEndpointResolver.class);

                DesktopSessionCoordinator coordinator = ctx.getBean(DesktopSessionCoordinator.class);
                DesktopSessionSnapshot opened = coordinator.open(
                    "owner", xvncResolved.target().id(), xvncResolved.revision(), new RequestKey("op-xvnc-wired-000001")
                );
                assertThat(opened.state()).isEqualTo(DesktopSessionState.OPEN);
                assertThat(forwardedPort.get()).isEqualTo(5921);
                coordinator.closeAll();
            });

        List<String> executedCommands = new CopyOnWriteArrayList<>();
        RemoteExecutor trackingExecutor = (req, sink, _) -> {
            executedCommands.add(req.command().commandLine());
            if (executedCommands.size() == 1) {
                sink.accept(new StreamFrame(StreamKind.STDOUT,
                    "RFB_PORT=5922\nXVNC_DISPLAY=22\nXVNC_PID=43210\nXVNC_AUTH_DIR=/tmp/.opermand-vnc-abc123\n".getBytes(StandardCharsets.UTF_8)));
            }
            return exitOkReport();
        };
        AtomicReference<RfbSessionOptions> seenRfbOpts = new AtomicReference<>();
        RfbClientFactory capturingRfb = (h, p, o, c) -> {
            seenRfbOpts.set(o);
            return rfbFactory.open(h, p, o, c);
        };
        new ApplicationContextRunner()
            .withUserConfiguration(DesktopAssembly.class)
            .withBean(DesktopLeaseService.class, () -> new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock))
            .withBean(TargetSource.class, () -> targetSource)
            .withBean(RemoteExecutor.class, () -> trackingExecutor)
            .withBean(RemoteForwarder.class, () -> forwarder)
            .withBean(RfbClientFactory.class, () -> capturingRfb)
            .withBean(X11PreflightCheck.class, () -> new X11PreflightCheck(
                tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)))
            .withBean(Digester.class, () -> digester)
            .withBean(Clock.class, () -> clock)
            .withBean(JsonMapper.class, () -> jsonMapper)
            .withAllowBeanDefinitionOverriding(true)
            .run(ctx -> {
                DesktopSessionCoordinator coordinator = ctx.getBean(DesktopSessionCoordinator.class);
                DesktopSessionSnapshot opened = coordinator.open(
                    "owner", xvncResolved.target().id(), xvncResolved.revision(), new RequestKey("op-xvnc-teardown-0001")
                );
                assertThat(seenRfbOpts.get().allowNoneSecurity()).isFalse();
                assertThat(seenRfbOpts.get().hasVncPassword()).isTrue();
                coordinator.close("owner", opened.sessionId(), opened.epoch());
                assertThat(executedCommands).hasSize(2);
                assertThat(executedCommands.get(1))
                    .contains("/proc/43210/cmdline")
                    .contains("kill -TERM 43210")
                    .contains("/tmp/.opermand-vnc-abc123");
            });

        new ApplicationContextRunner()
            .withUserConfiguration(DesktopAssembly.class)
            .withBean(DesktopLeaseService.class, () -> new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock))
            .withBean(TargetSource.class, () -> targetSource)
            .withBean(Digester.class, () -> digester)
            .withBean(Clock.class, () -> clock)
            .withBean(JsonMapper.class, () -> jsonMapper)
            .run(ctx -> {
                assertThat(ctx).hasNotFailed();
                DesktopSessionCoordinator.ManagedXvncEndpointResolver resolver =
                    ctx.getBean(DesktopSessionCoordinator.ManagedXvncEndpointResolver.class);
                assertThat(resolver).isNotInstanceOf(RemoteManagedXvncEndpointResolver.class);
                assertThatThrownBy(() -> resolver.resolveLoopbackRfbPort(xvncResolved.target(), "s-1", new CancelSource()))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE));
            });
    }

    private static ExecutionReport exitOkReport() {
        return new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
    }

    private ResolvedTarget resolvedLinuxXvncTarget(DesktopSettings desktop) {
        String id = "linux-xvnc";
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
}
