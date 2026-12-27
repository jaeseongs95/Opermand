package io.github.jaeseongs95.opermand.desktop.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.model.TeardownStatus;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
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
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
@ResourceLock("logback")
class DesktopSessionCoordinatorTest {

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final String OWNER_1 = "admin:1111";
    private static final String OWNER_2 = "admin:2222";
    private static final int MODE_0755 = 0x1ED;
    private static final int MODE_1777 = 0x3FF;

    private final Digester digester = new Sha256Digester();
    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3535")
    @Test
    @DisplayName("Full lifecycle: open, idempotent recovery, observe, input deduplication, authenticate, and CLEAN close teardown")
    void fullDesktopLifecycleAndInputValidation(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfbTarget = resolvedRfbTarget("linux-rfb", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(rfbTarget.target().id()) ? new TargetLookup.Found(rfbTarget) : new TargetLookup.NotRegistered(id);

        AtomicInteger forwardReleases = new AtomicInteger();
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    forwardReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };

        FakeRfbClient rfbClient = new FakeRfbClient(classifier);
        RfbClientFactory rfbFactory = (_, _, _, _) -> rfbClient;
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, rfbFactory, registry,
            new X11PreflightCheck(tmpDir, classifier), classifier, digester, clock, settings
        );

        RequestKey openKey = new RequestKey("op-open-000000000001");
        DesktopSessionSnapshot opened = coordinator.open(OWNER_1, rfbTarget.target().id(), rfbTarget.revision(), openKey);
        assertThat(opened.state()).isEqualTo(DesktopSessionState.OPEN);
        assertThat(opened.epoch()).isEqualTo(1L);
        assertThat(coordinator.activeSessionCount()).isEqualTo(1);

        // Idempotent open with same operationKey recovers the open session without allocating a second forward
        DesktopSessionSnapshot recovered = coordinator.open(OWNER_1, rfbTarget.target().id(), rfbTarget.revision(), openKey);
        assertThat(recovered.sessionId()).isEqualTo(opened.sessionId());

        // Different owner cannot steal recovered session
        assertThatThrownBy(() -> coordinator.open(OWNER_2, rfbTarget.target().id(), rfbTarget.revision(), openKey))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_OPEN_CONFLICT));

        // Status & observe
        DesktopSessionSnapshot status = coordinator.status(OWNER_1, opened.sessionId(), 1L);
        assertThat(status.nextInputSequence()).isEqualTo(1L);

        ObserveResult obs1 = coordinator.observe(OWNER_1, opened.sessionId(), 1L);
        assertThat(obs1.width()).isEqualTo(800);
        assertThat(obs1.height()).isEqualTo(600);
        assertThat(obs1.geometryRevision()).isEqualTo(1L);
        assertThat(obs1.pngBytes()).isNotEmpty();

        // Input sequence 1 + deduplication
        String key1 = "input-req-1";
        DesktopActions actions1 = new DesktopActions(List.of(new DesktopAction.PointerAction(100, 100, 1)));
        InputReceipt rec1 = coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 1L, key1, actions1);
        assertThat(rec1.sequence()).isEqualTo(1L);
        assertThat(rec1.state()).isEqualTo("sent");

        InputReceipt dupRec1 = coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 1L, key1, actions1);
        assertThat(dupRec1).isEqualTo(rec1);
        assertThat(rfbClient.dispatchedActions).hasSize(1);

        // Input conflict on same sequence with different payload or requestKey
        assertThatThrownBy(() -> coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 1L,
            "input-req-other", actions1))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_CONFLICT));

        // Out-of-order sequence
        assertThatThrownBy(() -> coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 3L,
            "input-req-3", actions1))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE));

        // Stale frame / geometry mismatch
        assertThatThrownBy(() -> coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 2L, 2L,
            "input-req-2", actions1))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_FRAME));

        // Pointer outside observed screen bounds -> DESKTOP_INVALID_INPUT
        assertThatThrownBy(() -> coordinator.input(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 2L,
            "input-req-2", new DesktopActions(List.of(new DesktopAction.PointerAction(900, 100, 1)))))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        // Authenticate: SAS and credential (secret buffer must be zeroed and not retained)
        InputReceipt sasRec = coordinator.authenticate(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 2L,
            "auth-sas-1", "sas", true, null);
        assertThat(sasRec.sequence()).isEqualTo(2L);

        char[] secret = "OneTimeSecret123!".toCharArray();
        InputReceipt credRec = coordinator.authenticate(OWNER_1, opened.sessionId(), 1L, obs1.frameId(), 1L, 3L,
            "auth-cred-1", "credential", true, secret);
        assertThat(credRec.sequence()).isEqualTo(3L);
        assertThat(secret).containsOnly('\0');
        assertThat(coordinator.status(OWNER_1, opened.sessionId(), 1L).lastInputReceipt()).isNull();

        // Close confirms input release + CLEAN SSH forward teardown
        CloseResult closed = coordinator.close(OWNER_1, opened.sessionId(), 1L);
        assertThat(closed.teardown().status()).isEqualTo(TeardownStatus.CLEAN);
        assertThat(closed.teardown().releaseSent()).isTrue();
        assertThat(closed.teardown().logout()).isFalse();
        assertThat(closed.teardown().closedForwards()).isEqualTo(1);
        assertThat(forwardReleases.get()).isEqualTo(1);
        assertThat(rfbClient.released).isTrue();
        assertThat(rfbClient.closed).isTrue();
        assertThat(coordinator.activeSessionCount()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3536")
    @Test
    @DisplayName("Xvnc open fails preflight on 0755 /tmp with DESKTOP_XVNC_START_FAILED before creating forward; passes preflight when 1777")
    void xvncOpenFailsPreflightOnNonStickyTmp(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget xvncTarget = resolvedXvncTarget("linux-xvnc", Toggle.ON);
        TargetSource targetSource = _ -> new TargetLookup.Found(xvncTarget);
        AtomicInteger forwardCalls = new AtomicInteger();
        RemoteForwarder forwarder = (_, _) -> {
            forwardCalls.incrementAndGet();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45902;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            });
        };
        X11PreflightCheck failingPreflight = new X11PreflightCheck(
            tmpDir,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_0755)
        );
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), failingPreflight, classifier, digester, clock, testSettings(tmpDir)
        );

        assertThatThrownBy(() -> coordinator.open(OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-xvnc-000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains("1777").contains("/tmp");
            });
        assertThat(forwardCalls.get()).isZero();
        assertThat(coordinator.activeSessionCount()).isZero();

        // Passing preflight + ManagedXvncEndpointResolver succeeds and opens session
        X11PreflightCheck passingPreflight = new X11PreflightCheck(
            tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );
        DesktopSessionCoordinator xvncCoordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), passingPreflight, classifier, digester, clock, testSettings(tmpDir),
            (_, _, _) -> 5999
        );
        DesktopSessionSnapshot snap = xvncCoordinator.open(OWNER_1, xvncTarget.target().id(), xvncTarget.revision(),
            new RequestKey("op-xvnc-ok-000000001"));
        assertThat(snap.state()).isEqualTo(DesktopSessionState.OPEN);
        assertThat(forwardCalls.get()).isEqualTo(1);
        assertThat(xvncCoordinator.close(OWNER_1, snap.sessionId(), 1L).teardown().isClean()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3537")
    @Test
    @DisplayName("close reports PARTIAL teardown and closeOwner isolates owners")
    void closeReportsPartialTeardownAndCloseOwnerIsolatesOwners(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget target1 = resolvedRfbTarget("linux-1", 5901, Toggle.ON);
        ResolvedTarget target2 = resolvedRfbTarget("linux-2", 5902, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target1.target().id())
            ? new TargetLookup.Found(target1)
            : new TargetLookup.Found(target2);

        RemoteForwarder forwarder = (req, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45900 + req.port() % 10;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            registry, new X11PreflightCheck(tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)),
            classifier, digester, clock, testSettings(tmpDir)
        );

        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, target1.target().id(), target1.revision(), new RequestKey("op-owner1-0000000001"));
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_2, target2.target().id(), target2.revision(), new RequestKey("op-owner2-0000000001"));

        // Attach a second forward to s1 whose release is INCOMPLETE to simulate partial teardown
        registry.register(s1.sessionId(), new ForwardHandle() {
            @Override
            public int localPort() {
                return 49999;
            }

            @Override
            public CleanupState release() {
                return CleanupState.INCOMPLETE;
            }
        });

        List<TeardownReceipt> owner1Receipts = coordinator.closeOwner(OWNER_1);
        assertThat(owner1Receipts).hasSize(1);
        assertThat(owner1Receipts.getFirst().status()).isEqualTo(TeardownStatus.PARTIAL);
        assertThat(owner1Receipts.getFirst().cleanupErrorCode()).isEqualTo("DESKTOP_TUNNEL_CLEANUP_UNKNOWN");
        assertThat(coordinator.activeSessionCount()).isEqualTo(1);

        // OWNER_2 session remains live and unaffected
        assertThat(coordinator.status(OWNER_2, s2.sessionId(), 1L).state()).isEqualTo(DesktopSessionState.OPEN);
        List<TeardownReceipt> shutdownReceipts = coordinator.closeAll();
        assertThat(shutdownReceipts).anyMatch(r -> r.status() == TeardownStatus.CLEAN);
        assertThat(coordinator.activeSessionCount()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3538")
    @Test
    @DisplayName("separates lease expiration (DESKTOP_EXPIRED) from start timeout (DESKTOP_START_TIMEOUT) and observe timeout (DESKTOP_TIMEOUT)")
    void separatesLeaseExpirationFromStartAndObserveTimeouts(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget target = resolvedRfbTarget("linux-rfb", 5901, Toggle.ON);
        TargetSource targetSource = _ -> new TargetLookup.Found(target);

        AtomicReference<ForwardOpenResult> nextForward = new AtomicReference<>(new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE));
        RemoteForwarder forwarder = (_, _) -> nextForward.get();
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        AtomicReference<FakeRfbClient> clientRef = new AtomicReference<>(new FakeRfbClient(classifier));
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> clientRef.get(),
            registry, new X11PreflightCheck(tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)),
            classifier, digester, clock, testSettings(tmpDir)
        );

        // 1. Start timeout before lease expires -> DESKTOP_START_TIMEOUT
        assertThatThrownBy(() -> coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-start-to-00000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT));

        // 2. Open successfully, then advance past idle TTL -> DESKTOP_EXPIRED (and cleans up forward)
        AtomicInteger released = new AtomicInteger();
        nextForward.set(new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45901;
            }

            @Override
            public CleanupState release() {
                released.incrementAndGet();
                return CleanupState.COMPLETE;
            }
        }));
        DesktopSessionSnapshot snap = coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-live-to-000000001"));

        // Observe timeout while lease is NOT expired -> DESKTOP_TIMEOUT (session stays alive)
        clientRef.get().failNextObserveTimeout = true;
        assertThatThrownBy(() -> coordinator.observe(OWNER_1, snap.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT));
        assertThat(coordinator.activeSessionCount()).isEqualTo(1);

        // Advance clock past idle TTL (2m) -> DESKTOP_EXPIRED
        clock.advance(Duration.ofMinutes(3));
        assertThatThrownBy(() -> coordinator.observe(OWNER_1, snap.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
        assertThat(released.get()).isEqualTo(1);
        assertThat(coordinator.activeSessionCount()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3539")
    @Test
    @DisplayName("Enforces target availability, capacity, resource busy, and stale target guards")
    void enforcesTargetAndCapacityGuards(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget targetA = resolvedRfbTarget("linux-a", 5901, Toggle.ON);
        ResolvedTarget targetB = resolvedRfbTarget("linux-b", 5902, Toggle.ON);
        ResolvedTarget noDesktop = resolvedNoDesktopTarget();
        ResolvedTarget disabledRfb = resolvedRfbTarget("linux-off", 5903, Toggle.OFF);
        ResolvedTarget rdpTarget = resolvedRdpTarget("win-rdp", Toggle.ON);

        Map<TargetId, TargetLookup> targets = Map.of(
            targetA.target().id(), new TargetLookup.Found(targetA),
            targetB.target().id(), new TargetLookup.Found(targetB),
            noDesktop.target().id(), new TargetLookup.Found(noDesktop),
            disabledRfb.target().id(), new TargetLookup.Found(disabledRfb),
            rdpTarget.target().id(), new TargetLookup.Found(rdpTarget),
            new TargetId("disabled"), new TargetLookup.Disabled(new TargetId("disabled"))
        );
        TargetSource targetSource = id -> targets.getOrDefault(id, new TargetLookup.NotRegistered(id));
        RemoteForwarder forwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45901;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );

        assertThatThrownBy(() -> coordinator.open(OWNER_1, new TargetId("unknown"), targetA.revision(), new RequestKey("op-missing-000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        assertThatThrownBy(() -> coordinator.open(OWNER_1, new TargetId("disabled"), targetA.revision(), new RequestKey("op-disabled-00000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNAVAILABLE));

        assertThatThrownBy(() -> coordinator.open(OWNER_1, targetA.target().id(), TargetRevision.of("b".repeat(64)), new RequestKey("op-rev-0000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));

        assertThatThrownBy(() -> coordinator.open(OWNER_1, noDesktop.target().id(), noDesktop.revision(), new RequestKey("op-none-000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_CONFIGURED));

        assertThatThrownBy(() -> coordinator.open(OWNER_1, disabledRfb.target().id(), disabledRfb.revision(), new RequestKey("op-off-0000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNAVAILABLE));

        assertThatThrownBy(() -> coordinator.open(OWNER_1, rdpTarget.target().id(), rdpTarget.revision(), new RequestKey("op-rdp-0000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE));

        coordinator.open(OWNER_1, targetA.target().id(), targetA.revision(), new RequestKey("op-a-000000000000001"));

        // Different owner on same targetA -> DESKTOP_RESOURCE_BUSY (must not leak an OPEN DB lease)
        assertThatThrownBy(() -> coordinator.open(OWNER_2, targetA.target().id(), targetA.revision(), new RequestKey("op-a-000000000000002")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_RESOURCE_BUSY));
        assertThat(leaseStore.countOpen()).isEqualTo(1L);

        // Same owner on targetB exceeds maxPerOwner=1 -> DESKTOP_CAPACITY (must not leak an OPEN DB lease)
        assertThatThrownBy(() -> coordinator.open(OWNER_1, targetB.target().id(), targetB.revision(), new RequestKey("op-b-000000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CAPACITY));
        assertThat(leaseStore.countOpen()).isEqualTo(1L);

        // Invalid owner / missing session / wrong epoch / closed lease / shutdown
        assertThatThrownBy(() -> coordinator.open("", targetA.target().id(), targetA.revision(), new RequestKey("op-bad-owner-0000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_BINDING));
        assertThatThrownBy(() -> coordinator.status(OWNER_1, "missing-session", 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> coordinator.close(OWNER_1, "missing-session", 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        DesktopSessionSnapshot active = coordinator.open(OWNER_1, targetA.target().id(), targetA.revision(), new RequestKey("op-a-000000000000001"));
        assertThatThrownBy(() -> coordinator.status(OWNER_2, active.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> coordinator.status(OWNER_1, active.sessionId(), 99L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));
        assertThatThrownBy(() -> coordinator.close(OWNER_2, active.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> coordinator.close(OWNER_1, active.sessionId(), 2L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));

        // Invalid authenticate inputs
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "sas", false, null))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "sas", true, "extra".toCharArray()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "unknown-auth", true, null))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "credential", true, "bad\npass".toCharArray()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "credential", true, new char[0]))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.authenticate(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L,
            "k1", "credential", true, new char[] {'\uD800'}))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        // Invalid input parameters & sending input before observing a frame -> DESKTOP_STALE_FRAME
        DesktopActions dummyActions = new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)));
        assertThatThrownBy(() -> coordinator.input(OWNER_1, active.sessionId(), 1L, "", 1L, 1L, "k1", dummyActions))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.input(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 0L, "k1", dummyActions))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.input(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L, "bad key!", dummyActions))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> coordinator.input(OWNER_1, active.sessionId(), 1L, "f:1", 1L, 1L, "k1", dummyActions))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_FRAME));

        // Close session then verify post-close status/re-open/close behavior
        coordinator.close(OWNER_1, active.sessionId(), 1L);
        assertThat(coordinator.close(OWNER_1, active.sessionId(), 1L).teardown().isClean()).isTrue();
        assertThatThrownBy(() -> coordinator.status(OWNER_1, active.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));
        assertThatThrownBy(() -> coordinator.open(OWNER_1, targetA.target().id(), targetA.revision(), new RequestKey("op-a-000000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));
        // Input conflict when same operationKey is reused with different target
        assertThatThrownBy(() -> coordinator.open(OWNER_1, targetB.target().id(), targetB.revision(), new RequestKey("op-a-000000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_OPEN_CONFLICT));

        // Transport failure during observe/sendInput closes session; guard refusal -> DESKTOP_STALE_TARGET
        InMemoryLeaseStore failLeaseStore = new InMemoryLeaseStore();
        DesktopLeaseService failLeaseService = new DesktopLeaseService(failLeaseStore, digester, clock);
        FakeRfbClient failingClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator failCoordinator = new DesktopSessionCoordinator(
            failLeaseService, targetSource, forwarder, (_, _, _, _) -> failingClient,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        DesktopSessionSnapshot sFail = failCoordinator.open(OWNER_1, targetA.target().id(), targetA.revision(), new RequestKey("op-fail-client-00001"));
        assertThat(failLeaseStore.countOpen()).isEqualTo(1L);
        failingClient.closed = true;
        assertThatThrownBy(() -> failCoordinator.status(OWNER_1, sFail.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
        assertThat(failLeaseStore.countOpen()).isZero();
        assertThat(failLeaseStore.findBySessionId(sFail.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // Expired live session closed explicitly -> DESKTOP_EXPIRED; expired persistent lease closed -> DESKTOP_EXPIRED
        FakeRfbClient liveClient2 = new FakeRfbClient(classifier);
        DesktopSessionCoordinator expCoordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> liveClient2,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        DesktopSessionSnapshot sExp = expCoordinator.open(OWNER_1, targetA.target().id(), targetA.revision(), new RequestKey("op-exp-close-0000001"));
        clock.advance(Duration.ofMinutes(3));
        assertThatThrownBy(() -> expCoordinator.close(OWNER_1, sExp.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
        // Second close after session was evicted and lease expired -> still DESKTOP_EXPIRED
        leaseService.expireAllOpenOnStartup();
        assertThatThrownBy(() -> expCoordinator.status(OWNER_1, sExp.sessionId(), 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        coordinator.closeAll();
        assertThatThrownBy(() -> coordinator.open(OWNER_1, targetB.target().id(), targetB.revision(), new RequestKey("op-after-shutdown-1")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3540")
    @Test
    @DisplayName("reapExpiredSessions re-checks idleExpiresAt inside ioLock so concurrent activity extensions are never evicted")
    void reapSkipsSessionsExtendedConcurrentlyUnderIoLock(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget target = resolvedRfbTarget("alpha", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            });
        };

        FakeRfbClient baseClient = new FakeRfbClient(classifier);
        java.util.concurrent.CountDownLatch statusEnteredIoLock = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowStatusToExtend = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger readStateCalls = new java.util.concurrent.atomic.AtomicInteger();
        RfbClientPort racingClient = new RfbClientPort() {
            @Override
            public DesktopFrame observe(Duration timeout) {
                return baseClient.observe(timeout);
            }

            @Override
            public void sendInput(DesktopActions actions) {
                baseClient.sendInput(actions);
            }

            @Override
            public boolean releaseHeldInputs() {
                return baseClient.releaseHeldInputs();
            }

            @Override
            public DesktopReadiness readState(Instant observedAt) {
                // On the status() call (second readState, after open), advance the clock past original
                // idleExpiresAt while ioLock is held and wait for reapExpiredSessions() to enqueue on ioLock.
                if (readStateCalls.incrementAndGet() == 2) {
                    clock.advance(Duration.ofSeconds(15));
                    statusEnteredIoLock.countDown();
                    try {
                        assertThat(allowStatusToExtend.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }
                return baseClient.readState(observedAt);
            }

            @Override
            public boolean isClosed() {
                return baseClient.isClosed();
            }

            @Override
            public void close() {
                baseClient.close();
            }
        };

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> racingClient,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );

        DesktopSessionSnapshot opened = coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-race-open-000001"));
        assertThat(opened.state()).isEqualTo(DesktopSessionState.OPEN);
        clock.advance(Duration.ofSeconds(110));

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<DesktopSessionSnapshot> statusFuture = exec.submit(
                    () -> coordinator.status(OWNER_1, opened.sessionId(), opened.epoch())
                );
                assertThat(statusEnteredIoLock.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

                java.util.concurrent.atomic.AtomicReference<Thread> reaperThread = new java.util.concurrent.atomic.AtomicReference<>();
                java.util.concurrent.Future<Integer> reapFuture = exec.submit(() -> {
                    reaperThread.set(Thread.currentThread());
                    return coordinator.reapExpiredSessions();
                });
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    Thread t = reaperThread.get();
                    if (t != null && t.getState() == Thread.State.BLOCKED) {
                        break;
                    }
                    Thread.onSpinWait();
                }
                assertThat(reaperThread.get()).isNotNull();
                assertThat(reaperThread.get().getState()).isEqualTo(Thread.State.BLOCKED);
                allowStatusToExtend.countDown();

                DesktopSessionSnapshot extended = statusFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(reapFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)).isZero();
                assertThat(extended.idleExpiresAt()).isGreaterThan(opened.idleExpiresAt());
                assertThat(coordinator.activeSessionCount()).isEqualTo(1);
                assertThat(coordinator.status(OWNER_1, opened.sessionId(), opened.epoch()).state()).isEqualTo(DesktopSessionState.OPEN);
            } finally {
                allowStatusToExtend.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
        assertThat(coordinator.close(OWNER_1, opened.sessionId(), opened.epoch()).teardown().isClean()).isTrue();

        // Active observe releases ioLock during frame wait so reap/close never deadlock; idle reap skips active observe
        FakeRfbClient baseClient2 = new FakeRfbClient(classifier);
        java.util.concurrent.CountDownLatch observeStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowObserveToReturn = new java.util.concurrent.CountDownLatch(1);
        RfbClientPort failingOnObserveClient = new RfbClientPort() {
            @Override public void sendInput(DesktopActions actions) { baseClient2.sendInput(actions); }
            @Override public boolean releaseHeldInputs() { return baseClient2.releaseHeldInputs(); }
            @Override public DesktopReadiness readState(Instant observedAt) { return baseClient2.readState(observedAt); }
            @Override public boolean isClosed() { return baseClient2.isClosed(); }
            @Override public void close() { baseClient2.close(); }
            @Override public DesktopFrame observe(Duration timeout) {
                clock.advance(Duration.ofSeconds(150));
                observeStarted.countDown();
                try {
                    assertThat(allowObserveToReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                throw new DesktopFailureException(classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.ATTEMPTED, "lost"));
            }
        };
        DesktopSessionCoordinator coord2 = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> failingOnObserveClient,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        DesktopSessionSnapshot s2 = coord2.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-race-open-000003"));
        try (ExecutorService exec2 = Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<ObserveResult> obsFuture = exec2.submit(
                    () -> coord2.observe(OWNER_1, s2.sessionId(), s2.epoch())
                );
                assertThat(observeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(coord2.reapExpiredSessions()).isZero();
                assertThat(coord2.activeSessionCount()).isEqualTo(1);
                allowObserveToReturn.countDown();
                assertThatThrownBy(() -> obsFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
                assertThat(coord2.activeSessionCount()).isZero();
            } finally {
                allowObserveToReturn.countDown();
                exec2.shutdownNow();
                assertThat(exec2.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
        // Absolute expiresAt overrides extended idleExpiresAt in reapExpiredSessions
        DesktopSessionSnapshot s3 = coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-race-open-000004"));
        assertThat(s3.state()).isEqualTo(DesktopSessionState.OPEN);
        clock.advance(Duration.ofMinutes(16));
        assertThat(coordinator.reapExpiredSessions()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3541")
    @Test
    @DisplayName("closeAll atomically fences admissionLock so concurrent open never leaves ghost sessions, forwards, or OPEN leases")
    void closeAllFencesConcurrentOpenAtomically(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        ResolvedTarget target = resolvedRfbTarget("alpha-closeall", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);

        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        java.util.concurrent.atomic.AtomicInteger fwdOpens = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger fwdReleases = new java.util.concurrent.atomic.AtomicInteger();
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            fwdOpens.incrementAndGet();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        java.util.concurrent.CountDownLatch passedShutdownCheck = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch closeAllReturnedEarly = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean openCompletedReserve = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean closeAllReturnedBeforeReserve = new java.util.concurrent.atomic.AtomicBoolean();
        coordinator.beforeReservePutForTest = () -> {
            passedShutdownCheck.countDown();
            try {
                // Under intact admissionLock fencing, closeAll blocks here until open inserts and releases the lock.
                closeAllReturnedBeforeReserve.set(closeAllReturnedEarly.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            openCompletedReserve.set(true);
        };

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-closeall-race-0001"))
                );
                assertThat(passedShutdownCheck.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                java.util.concurrent.atomic.AtomicBoolean reserveDoneAtCloseAllReturn = new java.util.concurrent.atomic.AtomicBoolean();
                java.util.concurrent.Future<List<TeardownReceipt>> closeAllFuture = exec.submit(() -> {
                    try {
                        List<TeardownReceipt> receipts = coordinator.closeAll();
                        reserveDoneAtCloseAllReturn.set(openCompletedReserve.get());
                        return receipts;
                    } finally {
                        closeAllReturnedEarly.countDown();
                    }
                });
                closeAllFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThatThrownBy(() -> openFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
                assertThat(closeAllReturnedBeforeReserve.get()).isFalse();
                assertThat(reserveDoneAtCloseAllReturn.get())
                    .as("closeAll must wait for an in-flight admissionLock reservation before snapshotting sessions")
                    .isTrue();
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(leaseStore.countOpen()).isZero();
                assertThat(fwdReleases.get()).isEqualTo(fwdOpens.get());
            } finally {
                closeAllReturnedEarly.countDown();
                exec.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3542")
    @Test
    @org.junit.jupiter.api.Timeout(10)
    @DisplayName("closeAll waits for pre-reserve open to roll back DB lease so dbOpenCount is zero upon return, and supports same-thread re-entry")
    void closeAllWaitsForPreReserveOpenAndObservesZeroOpenLeases(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        ResolvedTarget target = resolvedRfbTarget("alpha-prereserve", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        java.util.concurrent.atomic.AtomicInteger fwdOpens = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger fwdReleases = new java.util.concurrent.atomic.AtomicInteger();
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            fwdOpens.incrementAndGet();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 45902; }
                @Override public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };

        java.util.concurrent.CountDownLatch preReserveEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowPreReserveFinish = new java.util.concurrent.CountDownLatch(1);
        Digester pausingDigester = pausingDigester(leaseStore, preReserveEntered, allowPreReserveFinish);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, pausingDigester, clock, testSettings(tmpDir)
        );
        java.util.concurrent.atomic.AtomicReference<Thread> closeAllThread = new java.util.concurrent.atomic.AtomicReference<>();
        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-prereserve-00001"))
                );
                assertThat(preReserveEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(leaseStore.countOpen()).isEqualTo(1);
                assertThat(coordinator.activeSessionCount()).isZero();

                java.util.concurrent.Future<List<TeardownReceipt>> closeAllFuture = exec.submit(() -> {
                    closeAllThread.set(Thread.currentThread());
                    return coordinator.closeAll();
                });
                long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < waitDeadline) {
                    if (closeAllFuture.isDone()) {
                        break;
                    }
                    Thread t = closeAllThread.get();
                    if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
                        break;
                    }
                    Thread.onSpinWait();
                }
                assertThat(closeAllFuture.isDone()).isFalse();
                allowPreReserveFinish.countDown();

                // Immediately upon closeAll() return, before awaiting openFuture, DB and live counts must already be zero.
                closeAllFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(leaseStore.countOpen()).isZero();
                assertThat(fwdReleases.get()).isEqualTo(fwdOpens.get());

                assertThatThrownBy(() -> openFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
            } finally {
                allowPreReserveFinish.countDown();
                exec.shutdownNow();
            }
        }

        // Same-thread re-entry into closeAll() during pre-reserve open() must never self-deadlock.
        InMemoryLeaseStore reentryStore = new InMemoryLeaseStore();
        DesktopLeaseService reentryLeaseService = new DesktopLeaseService(reentryStore, digester, clock);
        java.util.concurrent.atomic.AtomicReference<DesktopSessionCoordinator> holder = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean reentered = new java.util.concurrent.atomic.AtomicBoolean();
        Digester reentryDigester = new Digester() {
            @Override
            public io.github.jaeseongs95.opermand.domain.id.Digest digest(byte[] bytes) {
                if (reentryStore.countOpen() == 1 && reentered.compareAndSet(false, true)) {
                    holder.get().closeAll();
                }
                return digester.digest(bytes);
            }

            @Override
            public io.github.jaeseongs95.opermand.domain.id.Digest digestUtf8(String text) {
                return digester.digestUtf8(text);
            }
        };
        DesktopSessionCoordinator reentryCoordinator = new DesktopSessionCoordinator(
            reentryLeaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, reentryDigester, clock, testSettings(tmpDir)
        );
        holder.set(reentryCoordinator);
        assertThatThrownBy(() -> reentryCoordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-reentry-00000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(reentered.get()).isTrue();
        assertThat(reentryCoordinator.activeSessionCount()).isZero();
        assertThat(reentryStore.countOpen()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3543")
    @Test
    @DisplayName("close between open closed check and OwnedForwardRegistry.openAndTrack preserves closed tombstone so no forward is ever opened")
    void closeBetweenClosedCheckAndForwardTrackPreservesTombstone(@TempDir Path tmpDir) throws Exception {
        MutableClock baseClock = new MutableClock();
        java.util.concurrent.CountDownLatch atOpenAndTrack = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowOpenAndTrack = new java.util.concurrent.CountDownLatch(1);
        Clock pausingClock = pausingClock(baseClock, atOpenAndTrack, allowOpenAndTrack);
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, baseClock);
        ResolvedTarget target = resolvedRfbTarget("alpha-tombstone-window", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);

        java.util.concurrent.atomic.AtomicInteger fwdOpens = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger fwdReleases = new java.util.concurrent.atomic.AtomicInteger();
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            fwdOpens.incrementAndGet();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 45912; }
                @Override public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, pausingClock);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            registry, new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, baseClock, testSettings(tmpDir)
        );
        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                RequestKey opKey = new RequestKey("op-tombstone-window-1");
                java.util.concurrent.Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, target.target().id(), target.revision(), opKey)
                );
                assertThat(atOpenAndTrack.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                DesktopLeaseRecord lease = leaseStore.findByOperationKey(opKey).orElseThrow();

                CloseResult closeResult = coordinator.close(OWNER_1, lease.sessionId(), lease.epoch());
                assertThat(closeResult.teardown().isClean()).isTrue();
                allowOpenAndTrack.countDown();

                assertThatThrownBy(() -> openFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
                assertThat(fwdOpens.get()).isZero();
                assertThat(fwdReleases.get()).isZero();
                assertThat(registry.activeForwardCount(lease.sessionId())).isZero();
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(leaseStore.countOpen()).isZero();
            } finally {
                allowOpenAndTrack.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3544")
    @Test
    @DisplayName("close during in-flight open preserves OwnedForwardRegistry closed tombstone until open finishes so late forwards are never leaked")
    void closeDuringInFlightOpenDoesNotLeakLateForward(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget target = resolvedXvncTarget("alpha-late-fwd", Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);

        java.util.concurrent.CountDownLatch resolveEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowResolveFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger fwdOpens = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger fwdReleases = new java.util.concurrent.atomic.AtomicInteger();

        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            fwdOpens.incrementAndGet();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45910;
                }

                @Override
                public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        DesktopSessionCoordinator.ManagedXvncEndpointResolver resolver = new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override
            public int resolveLoopbackRfbPort(Target t, String sessionId, CancelSource cancel) {
                resolveEntered.countDown();
                try {
                    assertThat(allowResolveFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return 5910;
            }

            @Override
            public boolean performsRemoteX11Preflight() {
                return true;
            }
        };
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            registry, new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir), resolver
        );

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                RequestKey opKey = new RequestKey("op-late-fwd-race-0001");
                java.util.concurrent.Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, target.target().id(), target.revision(), opKey)
                );
                assertThat(resolveEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                DesktopLeaseRecord lease = leaseStore.findByOperationKey(opKey).orElseThrow();

                CloseResult closeResult = coordinator.close(OWNER_1, lease.sessionId(), lease.epoch());
                assertThat(closeResult.teardown().isClean()).isTrue();
                allowResolveFinish.countDown();

                assertThatThrownBy(() -> openFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
                assertThat(registry.activeForwardCount(lease.sessionId())).isZero();
                assertThat(fwdReleases.get()).isEqualTo(fwdOpens.get());
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(leaseStore.countOpen()).isZero();
            } finally {
                allowResolveFinish.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3545")
    @Test
    @DisplayName("close while forwarder.open is blocked immediately releases late ForwardHandle when open resumes")
    void closeDuringForwardOpenReleasesLateHandle(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget target = resolvedRfbTarget("alpha-mid-fwd", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);

        java.util.concurrent.CountDownLatch fwdOpenEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowFwdOpenReturn = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger fwdOpens = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger fwdReleases = new java.util.concurrent.atomic.AtomicInteger();

        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            fwdOpens.incrementAndGet();
            fwdOpenEntered.countDown();
            try {
                assertThat(allowFwdOpenReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45911;
                }

                @Override
                public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            registry, new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                RequestKey opKey = new RequestKey("op-mid-fwd-race-00001");
                java.util.concurrent.Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, target.target().id(), target.revision(), opKey)
                );
                assertThat(fwdOpenEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                DesktopLeaseRecord lease = leaseStore.findByOperationKey(opKey).orElseThrow();

                CloseResult closeResult = coordinator.close(OWNER_1, lease.sessionId(), lease.epoch());
                assertThat(closeResult.teardown().isClean()).isTrue();
                allowFwdOpenReturn.countDown();

                assertThatThrownBy(() -> openFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex.getCause()).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
                assertThat(fwdOpens.get()).isEqualTo(1);
                assertThat(fwdReleases.get()).isEqualTo(1);
                assertThat(registry.activeForwardCount(lease.sessionId())).isZero();
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(leaseStore.countOpen()).isZero();
            } finally {
                allowFwdOpenReturn.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private DesktopRuntimeSettings testSettings(Path tmpDir) {
        return new DesktopRuntimeSettings(
            Duration.ofMinutes(15),
            Duration.ofMinutes(2),
            Duration.ofSeconds(5),
            Duration.ofSeconds(5),
            Duration.ofSeconds(2),
            2,
            1,
            4_194_304,
            true,
            tmpDir
        );
    }

    private ResolvedTarget resolvedRfbTarget(String id, int port, Toggle enabled) {
        Target target = new Target(
            new TargetId(id),
            TargetDisplayName.of(id),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.AttachedRfb(enabled, port, DesktopGeometry.standard())
        );
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY, TargetOs.LINUX), profile(AccessMode.READ_WRITE, TargetOs.LINUX), digester);
    }

    private ResolvedTarget resolvedXvncTarget(String id, Toggle enabled) {
        Target target = new Target(
            new TargetId(id),
            TargetDisplayName.of(id),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.ManagedXvnc(enabled, DesktopGeometry.standard())
        );
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY, TargetOs.LINUX), profile(AccessMode.READ_WRITE, TargetOs.LINUX), digester);
    }

    private Digester pausingDigester(
        InMemoryLeaseStore leaseStore,
        CountDownLatch entered,
        CountDownLatch allowFinish
    ) {
        AtomicBoolean pausedOnce = new AtomicBoolean();
        return new Digester() {
            @Override
            public io.github.jaeseongs95.opermand.domain.id.Digest digest(byte[] bytes) {
                if (leaseStore.countOpen() == 1 && pausedOnce.compareAndSet(false, true)) {
                    entered.countDown();
                    try {
                        assertThat(allowFinish.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }
                return digester.digest(bytes);
            }

            @Override
            public io.github.jaeseongs95.opermand.domain.id.Digest digestUtf8(String text) {
                return digester.digestUtf8(text);
            }
        };
    }

    private static Clock pausingClock(MutableClock baseClock, CountDownLatch entered, CountDownLatch allowFinish) {
        AtomicBoolean pausedOnce = new AtomicBoolean();
        return new Clock() {
            @Override public ZoneId getZone() { return baseClock.getZone(); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() {
                boolean insideOpenAndTrack = StackWalker.getInstance().walk(frames ->
                    frames.anyMatch(f -> f.getClassName().equals(OwnedForwardRegistry.class.getName())
                        && "openAndTrack".equals(f.getMethodName()))
                );
                if (insideOpenAndTrack && pausedOnce.compareAndSet(false, true)) {
                    entered.countDown();
                    try {
                        assertThat(allowFinish.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }
                return baseClock.instant();
            }
        };
    }

    private static DesktopSessionCoordinator.ManagedXvncEndpointResolver slowTeardownResolver(
        AtomicInteger portSeq,
        CountDownLatch releaseStarted,
        CountDownLatch unblockRelease,
        CountDownLatch releaseFinished
    ) {
        return new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override
            public boolean performsRemoteX11Preflight() {
                return true;
            }

            @Override
            public int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel) {
                return portSeq.getAndIncrement();
            }

            @Override
            public DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(
                Target target,
                TargetRevision expectedRevision,
                String sessionId,
                CancelSource cancel
            ) {
                int port = portSeq.getAndIncrement();
                return new DesktopSessionCoordinator.ManagedXvncEndpoint(
                    port, port - 5900, 70_000L + port, SecretValue.of("asyncpw1"), "/tmp/.opermand-vnc-" + port
                );
            }

            @Override
            public void releaseEndpoint(
                Target target,
                TargetRevision targetRevision,
                DesktopSessionCoordinator.ManagedXvncEndpoint endpoint
            ) {
                releaseStarted.countDown();
                awaitLatch(unblockRelease);
                releaseFinished.countDown();
            }
        };
    }

    private ResolvedTarget resolvedNoDesktopTarget() {
        Target target = new Target(
            new TargetId("linux-none"),
            TargetDisplayName.of("linux-none"),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.NoDesktop()
        );
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY, TargetOs.LINUX), profile(AccessMode.READ_WRITE, TargetOs.LINUX), digester);
    }

    private ResolvedTarget resolvedRdpTarget(String id, Toggle enabled) {
        Target target = new Target(
            new TargetId(id),
            TargetDisplayName.of(id),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.WINDOWS,
            WindowsRuntime.none(),
            Setting.unset(),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.Rdp(enabled, SecretReference.parse("secret://local-file/win-gui"), DesktopGeometry.standard())
        );
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY, TargetOs.WINDOWS), profile(AccessMode.READ_WRITE, TargetOs.WINDOWS), digester);
    }

    private static ConnectionProfile profile(AccessMode access, TargetOs os) {
        return new ConnectionProfile(
            "127.0.0.1",
            22,
            "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(),
            AuthMethod.KEY,
            Setting.given("key-ref"),
            os == TargetOs.LINUX ? Setting.given("/home/ops") : Setting.unset(),
            access,
            TtyMode.NO_TTY
        );
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock() {
            this.current = T0;
        }

        void advance(Duration delta) {
            current = current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private static final class FakeRfbClient implements RfbClientPort {
        private final DesktopFailureClassifier classifier;
        final List<DesktopActions> dispatchedActions = new ArrayList<>();
        boolean failNextObserveTimeout;
        boolean released;
        boolean closed;

        FakeRfbClient(DesktopFailureClassifier classifier) {
            this.classifier = classifier;
        }

        @Override
        public DesktopFrame observe(Duration timeout) {
            if (failNextObserveTimeout) {
                failNextObserveTimeout = false;
                throw new DesktopFailureException(classifier.operationTimeout());
            }
            return new DesktopFrame(800, 600, 1L, new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47});
        }

        @Override
        public void sendInput(DesktopActions actions) {
            dispatchedActions.add(actions);
        }

        @Override
        public boolean releaseHeldInputs() {
            released = true;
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
    }

    private static final class InMemoryLeaseStore implements DesktopLeaseStore {
        private final Map<String, DesktopLeaseRecord> bySession = new ConcurrentHashMap<>();

        @Override
        public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
            return bySession.values().stream()
                .filter(r -> r.operationKey().equals(operationKey))
                .findFirst();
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
            java.util.concurrent.atomic.AtomicBoolean updated = new java.util.concurrent.atomic.AtomicBoolean();
            bySession.computeIfPresent(sessionId, (_, current) -> {
                if (current.state() != DesktopLeaseState.OPEN || current.version() != expectedVersion) {
                    return current;
                }
                updated.set(true);
                return new DesktopLeaseRecord(
                    current.sessionId(), current.operationKey(), current.inputDigest(), current.targetId(),
                    current.targetRevision(), current.backend(), current.epoch(), DesktopLeaseState.CLOSED,
                    current.openedAt(), current.expiresAt(), closedAt, current.version() + 1L, current.owner()
                );
            });
            return updated.get();
        }

        @Override
        public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
            java.util.concurrent.atomic.AtomicBoolean updated = new java.util.concurrent.atomic.AtomicBoolean();
            bySession.computeIfPresent(sessionId, (_, current) -> {
                if (current.state() != DesktopLeaseState.OPEN || current.version() != expectedVersion) {
                    return current;
                }
                updated.set(true);
                return new DesktopLeaseRecord(
                    current.sessionId(), current.operationKey(), current.inputDigest(), current.targetId(),
                    current.targetRevision(), current.backend(), current.epoch(), DesktopLeaseState.EXPIRED,
                    current.openedAt(), current.expiresAt(), expiredAt, current.version() + 1L, current.owner()
                );
            });
            return updated.get();
        }

        @Override
        public int expireAllOpen(Instant expiredAt) {
            int count = 0;
            for (DesktopLeaseRecord r : List.copyOf(bySession.values())) {
                if (expireIfOpen(r.sessionId(), r.version(), expiredAt)) {
                    count++;
                }
            }
            return count;
        }

        @Override
        public List<DesktopLeaseRecord> listOpen() {
            return bySession.values().stream().filter(r -> r.state() == DesktopLeaseState.OPEN).toList();
        }

        @Override
        public long countOpen() {
            return listOpen().size();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3546")
    @Test
    @DisplayName("Covers RDP/NoDesktop/disabled target guards, input send failure cleanup, stale lease recovery errors, and client close error tolerance")
    void exercisesCoordinatorEdgeFailurePaths(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        TargetSource rdpSource = _ -> new TargetLookup.Found(resolvedRdpTarget("win-rdp", Toggle.ON));
        RemoteForwarder forwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45903;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        DesktopSessionCoordinator rdpCoord = new DesktopSessionCoordinator(
            leaseService, rdpSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        ResolvedTarget rdpTarget = resolvedRdpTarget("win-rdp", Toggle.ON);
        assertThatThrownBy(() -> rdpCoord.open(OWNER_1, rdpTarget.target().id(), rdpTarget.revision(), new RequestKey("op-rdp-0000000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE));

        ResolvedTarget rdpDisabled = resolvedRdpTarget("win-rdp-off", Toggle.OFF);
        DesktopSessionCoordinator disabledCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(rdpDisabled), forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        assertThatThrownBy(() -> disabledCoord.open(OWNER_1, rdpDisabled.target().id(), rdpDisabled.revision(), new RequestKey("op-rdp-off-000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNAVAILABLE));

        ResolvedTarget xvncDisabled = resolvedXvncTarget("xvnc-off", Toggle.OFF);
        DesktopSessionCoordinator xvncDisabledCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(xvncDisabled), forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        assertThatThrownBy(() -> xvncDisabledCoord.open(OWNER_1, xvncDisabled.target().id(), xvncDisabled.revision(), new RequestKey("op-xvnc-off-00000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNAVAILABLE));

        // Failing sendInput disposes session; close with throwing releaseHeldInputs/close still tears down cleanly; shutdown blocks new opens
        ResolvedTarget rfb = resolvedRfbTarget("rfb-edge", 5901, Toggle.ON);
        AtomicReference<RuntimeException> nextSendError = new AtomicReference<>();
        AtomicReference<RuntimeException> nextReleaseError = new AtomicReference<>();
        AtomicReference<RuntimeException> nextCloseError = new AtomicReference<>();
        DesktopSessionCoordinator rfbCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(rfb), forwarder, (_, _, _, _) -> new RfbClientPort() {
                private boolean closed;
                @Override
                public DesktopFrame observe(Duration timeout) {
                    return new DesktopFrame(800, 600, 1L, new byte[] {1, 2});
                }

                @Override
                public void sendInput(DesktopActions actions) {
                    if (nextSendError.get() != null) {
                        throw nextSendError.getAndSet(null);
                    }
                }

                @Override
                public boolean releaseHeldInputs() {
                    if (nextReleaseError.get() != null) {
                        throw nextReleaseError.getAndSet(null);
                    }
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
                    if (nextCloseError.get() != null) {
                        throw nextCloseError.getAndSet(null);
                    }
                }
            },
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        DesktopSessionSnapshot snap = rfbCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-flakey-open-00001"));
        ObserveResult obs = rfbCoord.observe(OWNER_1, snap.sessionId(), 1L);

        // Private credential input repeat on same sequence -> DESKTOP_INPUT_SEQUENCE; duplicate requestKey on next seq -> DESKTOP_INPUT_CONFLICT
        rfbCoord.authenticate(OWNER_1, snap.sessionId(), 1L, obs.frameId(), 1L, 1L, "priv-k1", "credential", true, "pw".toCharArray());
        assertThatThrownBy(() -> rfbCoord.authenticate(OWNER_1, snap.sessionId(), 1L, obs.frameId(), 1L, 1L, "priv-k1", "credential", true, "pw".toCharArray()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE));
        assertThatThrownBy(() -> rfbCoord.input(OWNER_1, snap.sessionId(), 1L, obs.frameId(), 1L, 2L, "priv-k1",
            new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, false)))))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_CONFLICT));

        // Throwing releaseHeldInputs & close on explicit close is tolerated
        nextReleaseError.set(new RuntimeException("release failed"));
        nextCloseError.set(new RuntimeException("close failed"));
        assertThat(rfbCoord.close(OWNER_1, snap.sessionId(), 1L).teardown().status()).isEqualTo(TeardownStatus.CLEAN);

        // New session whose sendInput throws cleans up and removes active session
        DesktopSessionSnapshot snap2 = rfbCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-flakey-open-00002"));
        ObserveResult obs2 = rfbCoord.observe(OWNER_1, snap2.sessionId(), 1L);
        nextSendError.set(new RuntimeException("send boom"));
        assertThatThrownBy(() -> rfbCoord.input(OWNER_1, snap2.sessionId(), 1L, obs2.frameId(), 1L, 1L, "send-k1",
            new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
            .isExactlyInstanceOf(RuntimeException.class)
            .hasMessage("send boom");
        assertThat(rfbCoord.activeSessionCount()).isZero();

        // Missing/wrong-epoch close & shutdown blocks new opens
        assertThatThrownBy(() -> rfbCoord.close(OWNER_1, snap2.sessionId(), 99L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));
        assertThatThrownBy(() -> rfbCoord.status(OWNER_1, "no-such-session", 1L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        rfbCoord.closeAll();
        assertThatThrownBy(() -> rfbCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-after-shutdown-01")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3547")
    @Test
    @DisplayName("Persistent lease ownership isolation: attributes lease to caller owner and refuses cross-owner status/observe/close while live, absent, expired, or closed")
    void enforcesPersistentLeaseOwnershipIsolationAcrossLiveAndEvictedStates(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfbTarget = resolvedRfbTarget("linux-rfb-iso", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(rfbTarget.target().id()) ? new TargetLookup.Found(rfbTarget) : new TargetLookup.NotRegistered(id);

        AtomicInteger forwardReleases = new AtomicInteger();
        RemoteForwarder forwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45911;
            }

            @Override
            public CleanupState release() {
                forwardReleases.incrementAndGet();
                return CleanupState.COMPLETE;
            }
        });

        FakeRfbClient rfbClient = new FakeRfbClient(classifier);
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> rfbClient,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );

        DesktopSessionSnapshot opened = coordinator.open(
            OWNER_1, rfbTarget.target().id(), rfbTarget.revision(), new RequestKey("op-owner-iso-00000001")
        );
        assertThat(leaseStore.findBySessionId(opened.sessionId()))
            .hasValueSatisfying(rec -> {
                assertThat(rec.owner()).isEqualTo(new OwnerId(OWNER_1));
                assertThat(rec.state()).isEqualTo(DesktopLeaseState.OPEN);
            });

        // While live: different owner cannot read status, observe, or close (with valid or wrong epoch) and never tears down the session.
        for (long epoch : List.of(opened.epoch(), 99L)) {
            assertDesktopNotFound(() -> coordinator.status(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> coordinator.observe(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> coordinator.close(OWNER_2, opened.sessionId(), epoch));
        }
        assertThat(coordinator.activeSessionCount()).isEqualTo(1);
        assertThat(forwardReleases.get()).isZero();
        assertThat(rfbClient.closed).isFalse();
        assertThat(coordinator.status(OWNER_1, opened.sessionId(), opened.epoch()).state()).isEqualTo(DesktopSessionState.OPEN);

        // After live eviction (fresh coordinator sharing only the persistent lease store) while lease is still OPEN:
        DesktopSessionCoordinator restartedCoordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        for (long epoch : List.of(opened.epoch(), 99L)) {
            assertDesktopNotFound(() -> restartedCoordinator.status(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.observe(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.close(OWNER_2, opened.sessionId(), epoch));
        }
        assertThat(leaseStore.findBySessionId(opened.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.OPEN));

        // After persistent lease transitions to EXPIRED: cross-owner still gets DESKTOP_NOT_FOUND (never DESKTOP_EXPIRED or DESKTOP_STALE_LEASE).
        leaseService.expireAllOpenOnStartup();
        assertThat(leaseStore.findBySessionId(opened.sessionId()))
            .hasValueSatisfying(rec -> {
                assertThat(rec.owner()).isEqualTo(new OwnerId(OWNER_1));
                assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED);
            });
        for (long epoch : List.of(opened.epoch(), 99L)) {
            assertDesktopNotFound(() -> restartedCoordinator.status(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.observe(OWNER_2, opened.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.close(OWNER_2, opened.sessionId(), epoch));
        }
        assertThatThrownBy(() -> restartedCoordinator.status(OWNER_1, opened.sessionId(), opened.epoch()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // After OWNER_1 opens and cleanly closes a second session (CLOSED persistent lease): cross-owner still gets DESKTOP_NOT_FOUND.
        DesktopSessionSnapshot closedSnap = restartedCoordinator.open(
            OWNER_1, rfbTarget.target().id(), rfbTarget.revision(), new RequestKey("op-owner-iso-00000002")
        );
        assertThat(restartedCoordinator.close(OWNER_1, closedSnap.sessionId(), closedSnap.epoch()).teardown().isClean()).isTrue();
        for (long epoch : List.of(closedSnap.epoch(), 99L)) {
            assertDesktopNotFound(() -> restartedCoordinator.status(OWNER_2, closedSnap.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.observe(OWNER_2, closedSnap.sessionId(), epoch));
            assertDesktopNotFound(() -> restartedCoordinator.close(OWNER_2, closedSnap.sessionId(), epoch));
        }
    }

    private static void assertDesktopNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3548")
    @Test
    @DisplayName("Covers default Xvnc resolver failure, race during open, dispatch guard refusal, observe error teardown, and capacity/validation edges")
    void coversCoordinatorRaceGuardAndValidationBranches(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfbA = resolvedRfbTarget("rfb-race-a", 5901, Toggle.ON);
        ResolvedTarget rfbB = resolvedRfbTarget("rfb-race-b", 5902, Toggle.ON);
        ResolvedTarget rfbC = resolvedRfbTarget("rfb-race-c", 5903, Toggle.ON);
        ResolvedTarget xvnc = resolvedXvncTarget("xvnc-default", Toggle.ON);

        // 1. Default 10-arg constructor Xvnc resolver fails with DESKTOP_BACKEND_UNAVAILABLE after passing preflight
        RemoteForwarder okForwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45920;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
        DesktopSessionCoordinator defaultXvncCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(xvnc), okForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> defaultXvncCoord.open(OWNER_1, xvnc.target().id(), xvnc.revision(), new RequestKey("op-default-xvnc-0001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE));

        // 2. Target changes mid-open -> beforeDispatch throws DispatchRefusedException -> mapped to DESKTOP_STALE_TARGET
        AtomicReference<TargetLookup> dynamicLookup = new AtomicReference<>(new TargetLookup.Found(rfbA));
        AtomicInteger lookupCalls = new AtomicInteger();
        TargetSource mutatingSource = id -> {
            if (lookupCalls.incrementAndGet() >= 2) {
                return new TargetLookup.NotRegistered(id);
            }
            return dynamicLookup.get();
        };
        RemoteForwarder guardedForwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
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
        DesktopSessionCoordinator guardCoord = new DesktopSessionCoordinator(
            leaseService, mutatingSource, guardedForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> guardCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-guard-missing-001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));

        // Target revision changes mid-open -> second branch of verifyTargetBeforeDispatch
        ResolvedTarget rfbAModified = resolvedRfbTarget("rfb-race-a", 5999, Toggle.ON);
        AtomicInteger revCalls = new AtomicInteger();
        DesktopSessionCoordinator revGuardCoord = new DesktopSessionCoordinator(
            leaseService, _ -> revCalls.incrementAndGet() >= 2 ? new TargetLookup.Found(rfbAModified) : new TargetLookup.Found(rfbA),
            guardedForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> revGuardCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-guard-rev-0000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));

        // 3. Lease expires during openPersistentLease -> immediate DESKTOP_EXPIRED before reserving slot
        DesktopLeaseStore advancingLeaseStore = new DesktopLeaseStore() {
            private final InMemoryLeaseStore delegate = new InMemoryLeaseStore();

            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return delegate.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return delegate.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                delegate.insert(record);
                clock.advance(Duration.ofMinutes(20));
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                return delegate.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                return delegate.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return delegate.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return delegate.listOpen();
            }

            @Override
            public long countOpen() {
                return delegate.countOpen();
            }
        };
        DesktopSessionCoordinator expOnLeaseCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(advancingLeaseStore, digester, clock),
            _ -> new TargetLookup.Found(rfbA), okForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> expOnLeaseCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-lease-pre-exp-001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // 4. RFB start timeout when lease already expired -> reclassifies DESKTOP_START_TIMEOUT as DESKTOP_EXPIRED
        DesktopSessionCoordinator startTimeoutExpCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(rfbA), okForwarder, (_, _, _, _) -> {
                clock.advance(Duration.ofMinutes(20));
                throw new DesktopFailureException(classifier.startTimeout());
            },
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> startTimeoutExpCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-rfb-to-exp-000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // 5. Session closed concurrently while rfbClientFactory.open() is in flight -> closes client quietly, throws DESKTOP_CLOSED, and persists CLOSED lease
        AtomicReference<DesktopSessionCoordinator> raceCoordRef = new AtomicReference<>();
        FakeRfbClient lateClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator raceCloseCoord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(rfbA), okForwarder, (_, _, _, _) -> {
                raceCoordRef.get().closeAll();
                return lateClient;
            },
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        raceCoordRef.set(raceCloseCoord);
        RequestKey raceCloseKey = new RequestKey("op-race-close-000001");
        assertThatThrownBy(() -> raceCloseCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), raceCloseKey))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(lateClient.closed).isTrue();
        assertThat(leaseStore.findByOperationKey(raceCloseKey))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 6. Shutdown race between initial check and reserveLiveSlot -> throws DESKTOP_CLOSED
        AtomicReference<DesktopSessionCoordinator> shutdownRaceRef = new AtomicReference<>();
        DesktopLeaseStore shutdownOnInsertStore = new DesktopLeaseStore() {
            private final InMemoryLeaseStore delegate = new InMemoryLeaseStore();

            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return delegate.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return delegate.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                delegate.insert(record);
                shutdownRaceRef.get().closeAll();
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                return delegate.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                return delegate.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return delegate.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return delegate.listOpen();
            }

            @Override
            public long countOpen() {
                return delegate.countOpen();
            }
        };
        DesktopSessionCoordinator shutdownRaceCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(shutdownOnInsertStore, digester, clock),
            _ -> new TargetLookup.Found(rfbA), okForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        shutdownRaceRef.set(shutdownRaceCoord);
        assertThatThrownBy(() -> shutdownRaceCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-shut-race-0000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(shutdownOnInsertStore.countOpen()).isZero();

        // 7. Global maxSessions capacity, observe non-timeout failure, observe lease-expired failure,
        //    input validation edges, private-to-normal sequence conflict, same-key different-digest conflict,
        //    close on absent EXPIRED lease, and ownerId validation edges
        DesktopRuntimeSettings capSettings = new DesktopRuntimeSettings(
            Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 2, 4_194_304, true, tmpDir
        );
        Map<TargetId, TargetLookup> multiTargets = Map.of(
            rfbA.target().id(), new TargetLookup.Found(rfbA),
            rfbB.target().id(), new TargetLookup.Found(rfbB),
            rfbC.target().id(), new TargetLookup.Found(rfbC)
        );
        AtomicReference<RuntimeException> nextObserveError = new AtomicReference<>();
        AtomicReference<Runnable> onObserveCallback = new AtomicReference<>();
        DesktopSessionCoordinator capCoord = new DesktopSessionCoordinator(
            leaseService, id -> multiTargets.getOrDefault(id, new TargetLookup.NotRegistered(id)),
            okForwarder, (_, _, _, _) -> new RfbClientPort() {
                private boolean closed;

                @Override
                public DesktopFrame observe(Duration timeout) {
                    Runnable cb = onObserveCallback.getAndSet(null);
                    if (cb != null) {
                        cb.run();
                    }
                    RuntimeException err = nextObserveError.getAndSet(null);
                    if (err != null) {
                        throw err;
                    }
                    return new DesktopFrame(800, 600, 1L, new byte[] {1, 2, 3});
                }

                @Override
                public void sendInput(DesktopActions actions) {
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
            },
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, capSettings
        );

        // validateOwnerId null & over-length
        assertThatThrownBy(() -> capCoord.open(null, rfbA.target().id(), rfbA.revision(), new RequestKey("op-null-owner-000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_BINDING));
        assertThatThrownBy(() -> capCoord.open("x".repeat(300), rfbA.target().id(), rfbA.revision(), new RequestKey("op-long-owner-000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_BINDING));

        DesktopSessionSnapshot sA = capCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-cap-a-00000000001"));
        DesktopSessionSnapshot sB = capCoord.open(OWNER_1, rfbB.target().id(), rfbB.revision(), new RequestKey("op-cap-b-00000000001"));
        // 3rd session hits global maxSessions=2 -> DESKTOP_CAPACITY
        assertThatThrownBy(() -> capCoord.open(OWNER_2, rfbC.target().id(), rfbC.revision(), new RequestKey("op-cap-c-00000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CAPACITY));

        ObserveResult obsA = capCoord.observe(OWNER_1, sA.sessionId(), sA.epoch());
        DesktopActions actKeyA = new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)));
        DesktopActions actKeyB = new DesktopActions(List.of(new DesktopAction.KeyAction(0x42, true)));

        // Input validation: geometryRevision < 1, frameId > 256, wrong frameId with matching geometryRevision
        assertThatThrownBy(() -> capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 0L, 1L, "k1", actKeyA))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), "f".repeat(257), 1L, 1L, "k1", actKeyA))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), "other-frame", 1L, 1L, "k1", actKeyA))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_FRAME));

        // Credential validation: null, >2048 chars, DEL (0x7f)
        assertThatThrownBy(() -> capCoord.authenticate(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 1L, "c1", "credential", true, null))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> capCoord.authenticate(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 1L, "c1", "credential", true, "a".repeat(2049).toCharArray()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> capCoord.authenticate(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 1L, "c1", "credential", true, new char[] {'a', 0x7f}))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        // Same sequence + same requestKey + DIFFERENT digest -> DESKTOP_INPUT_CONFLICT
        capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 1L, "same-k", actKeyA);
        assertThatThrownBy(() -> capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 1L, "same-k", actKeyB))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_CONFLICT));

        // Normal input replay against a previous private authenticate sequence (lastInputDigest == null) -> DESKTOP_INPUT_SEQUENCE
        capCoord.authenticate(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 2L, "auth-k2", "sas", true, null);
        assertThatThrownBy(() -> capCoord.input(OWNER_1, sA.sessionId(), sA.epoch(), obsA.frameId(), 1L, 2L, "auth-k2", actKeyA))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE));

        // Observe throws non-timeout DesktopFailureException while lease is active -> disposes session and rethrows
        nextObserveError.set(new DesktopFailureException(classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")));
        assertThatThrownBy(() -> capCoord.observe(OWNER_1, sA.sessionId(), sA.epoch()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));

        // Observe throws after lease expires during observe -> reclassifies as DESKTOP_EXPIRED and disposes session
        onObserveCallback.set(() -> clock.advance(Duration.ofMinutes(2)));
        nextObserveError.set(new DesktopFailureException(classifier.operationTimeout()));
        assertThatThrownBy(() -> capCoord.observe(OWNER_1, sB.sessionId(), sB.epoch()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // Absent EXPIRED persistent lease: status with wrong epoch -> DESKTOP_STALE_LEASE; close with matching epoch -> DESKTOP_EXPIRED
        leaseService.expireAllOpenOnStartup();
        assertThatThrownBy(() -> capCoord.status(OWNER_1, sB.sessionId(), 99L))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));
        assertThatThrownBy(() -> capCoord.close(OWNER_1, sB.sessionId(), sB.epoch()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // closePersistentLeaseQuietly swallows runtime exceptions from leaseStore.closeIfOpen, and mapLeaseRefusal handles DESKTOP_EXPIRED
        DesktopLeaseStore failingCloseStore = new DesktopLeaseStore() {
            private final InMemoryLeaseStore delegate = new InMemoryLeaseStore();

            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return delegate.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return delegate.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                delegate.insert(record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                throw new IllegalStateException("db unavailable");
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                return delegate.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return delegate.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return delegate.listOpen();
            }

            @Override
            public long countOpen() {
                return delegate.countOpen();
            }
        };
        DesktopSessionCoordinator quietCloseCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(failingCloseStore, digester, clock),
            _ -> new TargetLookup.Found(rfbA), okForwarder, (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, capSettings
        );
        DesktopSessionSnapshot sQ = quietCloseCoord.open(OWNER_1, rfbA.target().id(), rfbA.revision(), new RequestKey("op-quiet-close-00001"));
        assertThat(quietCloseCoord.close(OWNER_1, sQ.sessionId(), sQ.epoch()).teardown().isClean()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3549")
    @Test
    @DisplayName("reapExpiredSessions eagerly reclaims expired and idle desktop sessions without client close()")
    void reapsExpiredAndIdleSessionsEagerly(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-rfb-reap", 5905, Toggle.ON);
        RemoteForwarder okForwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return 45905;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
        DesktopRuntimeSettings singleSlotSettings = new DesktopRuntimeSettings(
            Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 1, 1, 4_194_304, true, tmpDir
        );
        DesktopSessionCoordinator coord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            okForwarder,
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            singleSlotSettings
        );

        DesktopSessionSnapshot first = coord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-1-0000000001"));
        assertThat(first.state()).isEqualTo(DesktopSessionState.OPEN);
        assertThatThrownBy(() -> coord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-2-0000000001")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_RESOURCE_BUSY));

        // Advance past idle TTL (2m) -> eager reap on open() reclaims capacity without close()
        clock.advance(Duration.ofMinutes(3));
        DesktopSessionSnapshot second = coord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-3-0000000001"));
        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());

        // Advance past full lease TTL (10m) -> DesktopSessionReaper invokes reapExpiredSessions() and closes lease
        clock.advance(Duration.ofMinutes(11));
        new io.github.jaeseongs95.opermand.desktop.runtime.DesktopSessionReaper(coord)
            .reapExpiredSessions();
        assertThat(coord.reapExpiredSessions()).isZero();
        DesktopSessionSnapshot third = coord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-4-0000000001"));
        assertThat(third.state()).isEqualTo(DesktopSessionState.OPEN);
        assertThat(leaseStore.findBySessionId(first.sessionId()))
            .isPresent()
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3550")
    @Test
    @DisplayName("Duplicate open awaits OPENING handshake and inputWithSnapshot returns atomic updated sequence")
    void duplicateOpenAwaitsOpeningHandshakeAndInputWithSnapshot(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-rfb-conc", 5906, Toggle.ON);
        java.util.concurrent.CountDownLatch openEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowOpenFinish = new java.util.concurrent.CountDownLatch(1);
        RemoteForwarder okForwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override public int localPort() { return 45906; }
            @Override public CleanupState release() { return CleanupState.COMPLETE; }
        });
        RfbClientFactory gatedRfb = (_, _, _, _) -> {
            openEntered.countDown();
            try {
                assertThat(allowOpenFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return new FakeRfbClient(classifier);
        };
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        DesktopSessionCoordinator coord = new DesktopSessionCoordinator(
            leaseService, _ -> new TargetLookup.Found(rfb), okForwarder, gatedRfb,
            registry, new X11PreflightCheck(tmpDir, classifier), classifier, digester, clock, testSettings(tmpDir)
        );
        RequestKey sameKey = new RequestKey("op-conc-open-0000001");
        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<DesktopSessionSnapshot> f1 = exec.submit(
                    () -> coord.open(OWNER_1, rfb.target().id(), rfb.revision(), sameKey)
                );
                assertThat(openEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> secondThread = new AtomicReference<>();
                java.util.concurrent.Future<DesktopSessionSnapshot> f2 = exec.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    return coord.open(OWNER_1, rfb.target().id(), rfb.revision(), sameKey);
                });
                long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (System.nanoTime() < waitDeadline) {
                    Thread t = secondThread.get();
                    if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING || t.getState() == Thread.State.BLOCKED)) {
                        break;
                    }
                    Thread.onSpinWait();
                }
                assertThat(secondThread.get()).isNotNull();
                assertThat(f2.isDone()).isFalse();
                allowOpenFinish.countDown();
                DesktopSessionSnapshot s1 = f1.get(5, java.util.concurrent.TimeUnit.SECONDS);
                DesktopSessionSnapshot s2 = f2.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(s2.sessionId()).isEqualTo(s1.sessionId());

                ObserveResult obs = coord.observe(OWNER_1, s1.sessionId(), s1.epoch());
                DesktopSessionCoordinator.InputOutcome outcome = coord.inputWithSnapshot(
                    OWNER_1, s1.sessionId(), s1.epoch(), obs.frameId(), obs.geometryRevision(), 1L, "inp-atomic-1",
                    new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))
                );
                assertThat(outcome.receipt().sequence()).isEqualTo(1L);
                assertThat(outcome.session().nextInputSequence()).isEqualTo(2L);
                assertThat(outcome.session().lastInputReceipt()).isEqualTo(outcome.receipt());
                coord.close(OWNER_1, s1.sessionId(), s1.epoch());
                assertThat(registry.teardownSession(s1.sessionId(), false).closedForwards()).isZero();
            } finally {
                allowOpenFinish.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3551")
    @Test
    @DisplayName("Xvnc authenticated endpoint disables NONE security, normalizes null authDir, skips local preflight when remote, and tolerates releaseEndpoint failures")
    void handlesAuthenticatedXvncEndpointAndReleaseFailure(@TempDir Path tmpDir) {
        DesktopSessionCoordinator.ManagedXvncEndpoint nullAuthDir = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5910, 10, 4242L, SecretValue.of("xvnc-secret"), null
        );
        assertThat(nullAuthDir.authDir()).isEmpty();
        DesktopSessionCoordinator.ManagedXvncEndpoint explicitAuthDir = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5910, 10, 4242L, SecretValue.of("xvnc-secret"), "/tmp/auth-dir"
        );
        assertThat(explicitAuthDir.authDir()).isEqualTo("/tmp/auth-dir");

        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget xvncTarget = resolvedXvncTarget("linux-xvnc-auth", Toggle.ON);
        AtomicReference<RfbSessionOptions> capturedOptions = new AtomicReference<>();
        AtomicBoolean releaseInvoked = new AtomicBoolean();

        DesktopSessionCoordinator.ManagedXvncEndpointResolver resolver = new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override
            public boolean performsRemoteX11Preflight() {
                return true;
            }

            @Override
            public int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel) {
                return 5910;
            }

            @Override
            public DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(
                Target target,
                TargetRevision expectedRevision,
                String sessionId,
                CancelSource cancel
            ) {
                return nullAuthDir;
            }

            @Override
            public void releaseEndpoint(Target target, TargetRevision targetRevision, DesktopSessionCoordinator.ManagedXvncEndpoint endpoint) {
                releaseInvoked.set(true);
                throw new IllegalStateException("remote Xvnc cleanup failed");
            }
        };

        // Failing local X11 preflight (0755) is skipped because performsRemoteX11Preflight() is true.
        X11PreflightCheck failingLocalPreflight = new X11PreflightCheck(
            tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_0755)
        );
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(xvncTarget),
            simpleForwarder(45910),
            (_, _, options, _) -> {
                capturedOptions.set(options);
                return new FakeRfbClient(classifier);
            },
            new OwnedForwardRegistry(classifier, clock),
            failingLocalPreflight,
            classifier,
            digester,
            clock,
            testSettings(tmpDir),
            resolver
        );

        DesktopSessionSnapshot snap = coordinator.open(
            OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-xvnc-auth-0000001")
        );
        assertThat(capturedOptions.get()).isNotNull();
        assertThat(capturedOptions.get().allowNoneSecurity()).isFalse();
        assertThat(capturedOptions.get().hasVncPassword()).isTrue();

        CloseResult closed = coordinator.close(OWNER_1, snap.sessionId(), snap.epoch());
        assertThat(releaseInvoked.get()).isTrue();
        assertThat(closed.teardown().isClean()).isTrue();
        assertThat(coordinator.activeSessionCount()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3552")
    @Test
    @DisplayName("Persists EXPIRED leases on status/input/close expiry, maps lease refusals, and tolerates expireIfOpen store errors")
    void persistsExpiryAcrossStatusInputCloseAndMapsLeaseRefusals(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore baseStore = new InMemoryLeaseStore();
        AtomicBoolean failExpireStore = new AtomicBoolean();
        AtomicBoolean expireDuringCloseStore = new AtomicBoolean();

        DesktopLeaseStore instrumentedStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return baseStore.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return baseStore.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                baseStore.insert(record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                if (expireDuringCloseStore.getAndSet(false)) {
                    baseStore.expireIfOpen(sessionId, expectedVersion, closedAt);
                    return false;
                }
                return baseStore.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                if (failExpireStore.getAndSet(false)) {
                    throw new IllegalStateException("lease store expire error");
                }
                return baseStore.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return baseStore.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return baseStore.listOpen();
            }

            @Override
            public long countOpen() {
                return baseStore.countOpen();
            }
        };

        DesktopLeaseService leaseService = new DesktopLeaseService(instrumentedStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-exp-paths", 5901, Toggle.ON);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45931),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );

        // 1. status() on idle-expired session throws DESKTOP_EXPIRED and persists EXPIRED in lease store
        RequestKey statusKey = new RequestKey("op-exp-status-000001");
        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), statusKey);
        clock.advance(Duration.ofMinutes(3));
        assertDesktopError(() -> coordinator.status(OWNER_1, s1.sessionId(), s1.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);
        assertThat(baseStore.findBySessionId(s1.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        // Re-opening with the operationKey of an EXPIRED lease maps RequestRefusedException(DESKTOP_EXPIRED)
        assertDesktopError(
            () -> coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), statusKey),
            DesktopErrorCode.DESKTOP_EXPIRED
        );

        // 2. input() on idle-expired session throws DESKTOP_EXPIRED and persists EXPIRED in lease store
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-exp-input-0000001"));
        ObserveResult obs2 = coordinator.observe(OWNER_1, s2.sessionId(), s2.epoch());
        clock.advance(Duration.ofMinutes(3));
        assertDesktopError(
            () -> coordinator.input(
                OWNER_1, s2.sessionId(), s2.epoch(), obs2.frameId(), obs2.geometryRevision(), 1L, "inp-exp-1",
                new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))
            ),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        assertThat(baseStore.findBySessionId(s2.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        // 3. status() and close() on absolute expiresAt expiration (> 15m lease TTL)
        DesktopSessionSnapshot s3 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-exp-abs-000000001"));
        clock.advance(Duration.ofMinutes(16));
        assertDesktopError(() -> coordinator.status(OWNER_1, s3.sessionId(), s3.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        DesktopSessionSnapshot s4 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-exp-abs-close-001"));
        clock.advance(Duration.ofMinutes(16));
        assertDesktopError(() -> coordinator.close(OWNER_1, s4.sessionId(), s4.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 4. closeAbsentOrExpiredSession when lease transitions to EXPIRED concurrently during closeIfOpen -> maps RequestRefusedException
        DesktopSessionSnapshot s5 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-exp-close-race-01"));
        DesktopSessionCoordinator restartedCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45932),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        expireDuringCloseStore.set(true);
        assertDesktopError(
            () -> restartedCoord.close(OWNER_1, s5.sessionId(), s5.epoch()),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        coordinator.close(OWNER_1, s5.sessionId(), s5.epoch());

        // 5. expirePersistentLeaseQuietly swallows runtime exceptions from store.expireIfOpen
        DesktopSessionSnapshot s6 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-exp-quiet-0000001"));
        assertThat(s6.state()).isEqualTo(DesktopSessionState.OPEN);
        clock.advance(Duration.ofMinutes(3));
        failExpireStore.set(true);
        assertThat(coordinator.reapExpiredSessions()).isEqualTo(1);
        assertThat(coordinator.activeSessionCount()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3553")
    @Test
    @DisplayName("Handles observe mid-flight expiration, exception classification, concurrent close, and unchecked runtime cleanup")
    void handlesObserveMidFlightExpiryAndFailureEdgePaths(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-obs-edge", 5901, Toggle.ON);

        AtomicReference<Runnable> onObserve = new AtomicReference<>();
        AtomicReference<RuntimeException> observeThrow = new AtomicReference<>();
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45941),
            (_, _, _, _) -> new RfbClientPort() {
                private boolean closed;

                @Override
                public DesktopFrame observe(Duration timeout) {
                    Runnable hook = onObserve.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    RuntimeException err = observeThrow.getAndSet(null);
                    if (err != null) {
                        throw err;
                    }
                    return new DesktopFrame(800, 600, 1L, new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47});
                }

                @Override
                public void sendInput(DesktopActions actions) {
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
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );

        // 1. Lease expires (expiresAt) while observe() returns a frame -> disposes and throws DESKTOP_EXPIRED
        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-ret-exp-00001"));
        onObserve.set(() -> clock.advance(Duration.ofMinutes(16)));
        assertDesktopError(() -> coordinator.observe(OWNER_1, s1.sessionId(), s1.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);
        assertThat(leaseStore.findBySessionId(s1.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        // 2. Absolute expiresAt expires and reapExpiredSessions() marks session.expired=true while observe() is active and returns a frame
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-reaped-ret-01"));
        onObserve.set(() -> {
            clock.advance(Duration.ofMinutes(16));
            assertThat(coordinator.reapExpiredSessions()).isEqualTo(1);
        });
        assertDesktopError(() -> coordinator.observe(OWNER_1, s2.sessionId(), s2.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 3. observe() throws DesktopFailureException(DESKTOP_EXPIRED) directly while session.expired is false
        DesktopSessionSnapshot s3 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-throw-exp-001"));
        observeThrow.set(new DesktopFailureException(classifier.leaseExpired()));
        assertDesktopError(() -> coordinator.observe(OWNER_1, s3.sessionId(), s3.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 4. observe() throws non-expired failure AFTER reapExpiredSessions() marked session.expired=true
        DesktopSessionSnapshot s4 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-reaped-err-01"));
        onObserve.set(() -> {
            clock.advance(Duration.ofMinutes(16));
            coordinator.reapExpiredSessions();
        });
        observeThrow.set(new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
        ));
        assertDesktopError(() -> coordinator.observe(OWNER_1, s4.sessionId(), s4.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 5. observe() advances past idle TTL (not absolute expiresAt) and throws DESKTOP_TIMEOUT -> reclassified as DESKTOP_EXPIRED
        DesktopSessionSnapshot s5 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-idle-to-00001"));
        onObserve.set(() -> clock.advance(Duration.ofMinutes(3)));
        observeThrow.set(new DesktopFailureException(classifier.operationTimeout()));
        assertDesktopError(() -> coordinator.observe(OWNER_1, s5.sessionId(), s5.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 6. observe() throws DESKTOP_TRANSPORT_CLOSED after concurrent close() already closed the session
        DesktopSessionSnapshot s6 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-closed-err-01"));
        onObserve.set(() -> coordinator.close(OWNER_1, s6.sessionId(), s6.epoch()));
        observeThrow.set(new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
        ));
        assertDesktopError(() -> coordinator.observe(OWNER_1, s6.sessionId(), s6.epoch()), DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED);

        // 7. Unchecked non-DesktopFailureException in observe() disposes the session and persists CLOSED immediately
        DesktopSessionSnapshot s7 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-runtime-00001"));
        observeThrow.set(new IllegalStateException("unexpected encoder crash"));
        assertThatThrownBy(() -> coordinator.observe(OWNER_1, s7.sessionId(), s7.epoch()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("unexpected encoder crash");
        assertThat(coordinator.activeSessionCount()).isZero();
        assertThat(leaseStore.findBySessionId(s7.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));
        clock.advance(Duration.ofMinutes(3));
        assertThat(coordinator.reapExpiredSessions()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3554")
    @Test
    @DisplayName("Covers concurrent recoverExistingSession failure/timeout/interrupt/owner/expiry paths and ioLock close/reap races")
    void coversConcurrentOpenRecoveryAndReapLockRaces(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-conc-edge", 5901, Toggle.ON);

        // 1. Concurrent open where first open throws unexpected RuntimeException -> second gets DESKTOP_TRANSPORT_FAILED
        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch allowFail1 = new CountDownLatch(1);
        DesktopSessionCoordinator runtimeFailCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45951),
            (_, _, _, _) -> {
                entered1.countDown();
                awaitLatch(allowFail1);
                throw new IllegalStateException("unexpected driver failure");
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        RequestKey keyRuntime = new RequestKey("op-conc-runtime-0001");
        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                Future<DesktopSessionSnapshot> f1 = exec.submit(() -> runtimeFailCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRuntime));
                assertThat(entered1.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> waiterThread = new AtomicReference<>();
                Future<DesktopSessionSnapshot> f2 = exec.submit(() -> {
                    waiterThread.set(Thread.currentThread());
                    return runtimeFailCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRuntime);
                });
                awaitThreadState(waiterThread, Thread.State.TIMED_WAITING);
                allowFail1.countDown();

                assertThatThrownBy(() -> f1.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> f2.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED));
                assertThat(runtimeFailCoord.activeSessionCount()).isZero();
            } finally {
                allowFail1.countDown();
                exec.shutdownNow();
            }
        }

        // 2. Concurrent open where first open throws DesktopFailureException -> second receives the same DesktopFailureException
        CountDownLatch entered2 = new CountDownLatch(1);
        CountDownLatch allowFail2 = new CountDownLatch(1);
        DesktopSessionCoordinator dfeFailCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45952),
            (_, _, _, _) -> {
                entered2.countDown();
                awaitLatch(allowFail2);
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_AUTH_FAILED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        RequestKey keyDfe = new RequestKey("op-conc-dfe-00000001");
        try (ExecutorService exec2 = Executors.newFixedThreadPool(2)) {
            try {
                Future<DesktopSessionSnapshot> f1 = exec2.submit(() -> dfeFailCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyDfe));
                assertThat(entered2.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> waiterThread = new AtomicReference<>();
                Future<DesktopSessionSnapshot> f2 = exec2.submit(() -> {
                    waiterThread.set(Thread.currentThread());
                    return dfeFailCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyDfe);
                });
                awaitThreadState(waiterThread, Thread.State.TIMED_WAITING);
                allowFail2.countDown();

                assertThatThrownBy(() -> f1.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_AUTH_FAILED));
                assertThatThrownBy(() -> f2.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_AUTH_FAILED));
            } finally {
                allowFail2.countDown();
                exec2.shutdownNow();
            }
        }

        // 3. While OPENING: status() throws DESKTOP_CLOSED, duplicate open times out (DESKTOP_START_TIMEOUT),
        //    interrupted duplicate open throws DESKTOP_CLOSED, and reapExpiredSessions() fails readyFuture with DESKTOP_EXPIRED
        CountDownLatch entered3 = new CountDownLatch(1);
        CountDownLatch allowOpen3 = new CountDownLatch(1);
        DesktopRuntimeSettings shortConnectSettings = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofMillis(80),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
        DesktopSessionCoordinator openingCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45953),
            (_, _, _, _) -> {
                entered3.countDown();
                awaitLatch(allowOpen3);
                return new FakeRfbClient(classifier);
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            shortConnectSettings
        );
        RequestKey keyOpening = new RequestKey("op-conc-opening-0001");
        try (ExecutorService exec3 = Executors.newFixedThreadPool(1)) {
            try {
                Future<DesktopSessionSnapshot> fOpen = exec3.submit(
                    () -> openingCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyOpening)
                );
                assertThat(entered3.await(5, TimeUnit.SECONDS)).isTrue();

                String openingSessionId = leaseStore.findByOperationKey(keyOpening).orElseThrow().sessionId();
                assertDesktopError(() -> openingCoord.status(OWNER_1, openingSessionId, 1L), DesktopErrorCode.DESKTOP_CLOSED);
                assertDesktopError(
                    () -> openingCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyOpening),
                    DesktopErrorCode.DESKTOP_START_TIMEOUT
                );

                Thread.currentThread().interrupt();
                boolean interruptedInFinally;
                try {
                    assertDesktopError(
                        () -> openingCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyOpening),
                        DesktopErrorCode.DESKTOP_CLOSED
                    );
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    interruptedInFinally = Thread.interrupted();
                }
                assertThat(interruptedInFinally).isTrue();

                // Reaping while OPENING completes readyFuture with DESKTOP_EXPIRED
                clock.advance(Duration.ofMinutes(16));
                assertThat(openingCoord.reapExpiredSessions()).isEqualTo(1);
                allowOpen3.countDown();
                assertThatThrownBy(() -> fOpen.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
            } finally {
                allowOpen3.countDown();
                exec3.shutdownNow();
            }
        }

        // 4. recoverExistingSession handles expiry during lookup, dead transport, and defense-in-depth owner mismatch
        AtomicBoolean advanceOnLookup = new AtomicBoolean();
        AtomicReference<FakeRfbClient> activeClientRef = new AtomicReference<>();
        DesktopLeaseService mismatchedOwnerLeaseService = new DesktopLeaseService(leaseStore, digester, clock) {
            @Override
            public DesktopLeaseRecord open(
                RequestKey operationKey,
                OwnerId owner,
                TargetId targetId,
                TargetRevision targetRevision,
                DesktopLeaseBackend backend,
                Duration ttl
            ) {
                if (OWNER_2.equals(owner.value())) {
                    return leaseStore.findByOperationKey(operationKey).orElseThrow();
                }
                return super.open(operationKey, owner, targetId, targetRevision, backend, ttl);
            }
        };
        DesktopSessionCoordinator recoverCoord = new DesktopSessionCoordinator(
            mismatchedOwnerLeaseService,
            _ -> {
                if (advanceOnLookup.getAndSet(false)) {
                    clock.advance(Duration.ofMinutes(3));
                }
                return new TargetLookup.Found(rfb);
            },
            simpleForwarder(45954),
            (_, _, _, _) -> {
                FakeRfbClient client = new FakeRfbClient(classifier);
                activeClientRef.set(client);
                return client;
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        RequestKey keyRecoverExp = new RequestKey("op-recover-exp-00001");
        DesktopSessionSnapshot sRec1 = recoverCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRecoverExp);
        assertDesktopNotFound(() -> recoverCoord.open(OWNER_2, rfb.target().id(), rfb.revision(), keyRecoverExp));
        advanceOnLookup.set(true);
        assertDesktopError(
            () -> recoverCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRecoverExp),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        assertThat(leaseStore.findBySessionId(sRec1.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        RequestKey keyRecoverClosed = new RequestKey("op-recover-dead-0001");
        recoverCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRecoverClosed);
        activeClientRef.get().closed = true;
        assertDesktopError(
            () -> recoverCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keyRecoverClosed),
            DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED
        );

        // 5. Close wins ioLock before reapExpiredSessions() -> reaper sees session.closed and skips it
        CountDownLatch closeInsideDispose = new CountDownLatch(1);
        CountDownLatch allowCloseFinish = new CountDownLatch(1);
        DesktopSessionCoordinator closeReapRaceCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45955),
            (_, _, _, _) -> new RfbClientPort() {
                private boolean closed;
                @Override public DesktopFrame observe(Duration timeout) { return new DesktopFrame(4, 3, 1L, new byte[]{1, 2}); }
                @Override public void sendInput(DesktopActions actions) { }
                @Override public DesktopReadiness readState(Instant observedAt) { return DesktopReadiness.transportReady(observedAt); }
                @Override public boolean isClosed() { return closed; }
                @Override public void close() { closed = true; }
                @Override public boolean releaseHeldInputs() {
                    clock.advance(Duration.ofMinutes(3));
                    closeInsideDispose.countDown();
                    awaitLatch(allowCloseFinish);
                    return true;
                }
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        DesktopSessionSnapshot sCloseRace = closeReapRaceCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-close-reap-000001"));
        try (ExecutorService exec4 = Executors.newFixedThreadPool(2)) {
            try {
                Future<CloseResult> closeFuture = exec4.submit(
                    () -> closeReapRaceCoord.close(OWNER_1, sCloseRace.sessionId(), sCloseRace.epoch())
                );
                assertThat(closeInsideDispose.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> reaperThread = new AtomicReference<>();
                Future<Integer> reapFuture = exec4.submit(() -> {
                    reaperThread.set(Thread.currentThread());
                    return closeReapRaceCoord.reapExpiredSessions();
                });
                awaitThreadState(reaperThread, Thread.State.BLOCKED);
                allowCloseFinish.countDown();
                assertThat(closeFuture.get(5, TimeUnit.SECONDS).teardown().isClean()).isTrue();
                assertThat(reapFuture.get(5, TimeUnit.SECONDS)).isZero();
            } finally {
                allowCloseFinish.countDown();
                exec4.shutdownNow();
            }
        }

        // 6. reapExpiredSessions() wins ioLock and marks session.expired=true before status() acquires ioLock -> DESKTOP_EXPIRED
        CountDownLatch reapInsideClose = new CountDownLatch(1);
        CountDownLatch allowReapFinish = new CountDownLatch(1);
        DesktopSessionCoordinator reapStatusRaceCoord = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45956),
            (_, _, _, _) -> new RfbClientPort() {
                private boolean closed;
                @Override public DesktopFrame observe(Duration timeout) { return new DesktopFrame(4, 3, 1L, new byte[]{1, 2}); }
                @Override public void sendInput(DesktopActions actions) { }
                @Override public boolean releaseHeldInputs() { return true; }
                @Override public DesktopReadiness readState(Instant observedAt) { return DesktopReadiness.transportReady(observedAt); }
                @Override public boolean isClosed() { return closed; }
                @Override public void close() {
                    closed = true;
                    reapInsideClose.countDown();
                    awaitLatch(allowReapFinish);
                }
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        DesktopSessionSnapshot sReapRace = reapStatusRaceCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-status-00001"));
        clock.advance(Duration.ofMinutes(3));
        try (ExecutorService exec5 = Executors.newFixedThreadPool(2)) {
            try {
                Future<Integer> reapFuture = exec5.submit(reapStatusRaceCoord::reapExpiredSessions);
                assertThat(reapInsideClose.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> statusThread = new AtomicReference<>();
                Future<DesktopSessionSnapshot> statusFuture = exec5.submit(() -> {
                    statusThread.set(Thread.currentThread());
                    return reapStatusRaceCoord.status(OWNER_1, sReapRace.sessionId(), sReapRace.epoch());
                });
                awaitThreadState(statusThread, Thread.State.BLOCKED);
                allowReapFinish.countDown();
                assertThat(reapFuture.get(5, TimeUnit.SECONDS)).isEqualTo(1);
                assertThatThrownBy(() -> statusFuture.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
            } finally {
                allowReapFinish.countDown();
                exec5.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3555")
    @Test
    @DisplayName("Closes persistent DB lease on transport closed across status, observe, input, and open recovery, and expires absent overdue OPEN leases")
    void closesPersistentLeaseOnTransportClosedAndExpiresAbsentOverdueLeases(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-lease-sync", 5901, Toggle.ON);
        AtomicReference<FakeRfbClient> activeClient = new AtomicReference<>();
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45960),
            (_, _, _, _) -> {
                FakeRfbClient client = new FakeRfbClient(classifier);
                activeClient.set(client);
                return client;
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );

        // 1. Transport closed during input() closes persistent DB lease
        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-lease-input-00001"));
        ObserveResult obs1 = coordinator.observe(OWNER_1, s1.sessionId(), s1.epoch());
        activeClient.get().closed = true;
        assertDesktopError(
            () -> coordinator.input(
                OWNER_1, s1.sessionId(), s1.epoch(), obs1.frameId(), obs1.geometryRevision(), 1L, "k1",
                new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))
            ),
            DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED
        );
        assertThat(leaseStore.countOpen()).isZero();
        assertThat(leaseStore.findBySessionId(s1.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 2. Transport closed during observe() closes persistent DB lease
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-lease-obs-0000002"));
        activeClient.get().closed = true;
        assertDesktopError(
            () -> coordinator.observe(OWNER_1, s2.sessionId(), s2.epoch()),
            DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED
        );
        assertThat(leaseStore.countOpen()).isZero();
        assertThat(leaseStore.findBySessionId(s2.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 3. Transport closed during recoverExistingSession() (duplicate open) closes persistent DB lease
        RequestKey recoverKey = new RequestKey("op-lease-rec-0000003");
        DesktopSessionSnapshot s3 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), recoverKey);
        activeClient.get().closed = true;
        assertDesktopError(
            () -> coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), recoverKey),
            DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED
        );
        assertThat(leaseStore.countOpen()).isZero();
        assertThat(leaseStore.findBySessionId(s3.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 4. Absent-from-memory OPEN lease whose expiresAt <= now is expired cleanly on status() and close()
        DesktopLeaseRecord overdueForStatus = leaseService.open(
            new RequestKey("op-absent-exp-000004"), new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(),
            DesktopLeaseBackend.RFB, Duration.ofMinutes(1)
        );
        DesktopLeaseRecord overdueForClose = leaseService.open(
            new RequestKey("op-absent-exp-000005"), new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(),
            DesktopLeaseBackend.RFB, Duration.ofMinutes(1)
        );
        assertThat(leaseStore.countOpen()).isEqualTo(2L);
        clock.advance(Duration.ofMinutes(2));

        assertDesktopError(
            () -> coordinator.status(OWNER_1, overdueForStatus.sessionId(), overdueForStatus.epoch()),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        assertThat(leaseStore.findBySessionId(overdueForStatus.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        assertDesktopError(
            () -> coordinator.close(OWNER_1, overdueForClose.sessionId(), overdueForClose.epoch()),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        assertThat(leaseStore.findBySessionId(overdueForClose.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
        assertThat(leaseStore.countOpen()).isZero();
        coordinator.closeAll();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3556")
    @Test
    @DisplayName("Releases resolved Xvnc endpoint immediately when session is closed or shut down concurrently during resolveEndpoint")
    void releasesXvncEndpointWhenClosedConcurrentlyDuringResolveEndpoint(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget xvncTarget = resolvedXvncTarget("linux-xvnc-race", Toggle.ON);

        CountDownLatch resolveEntered = new CountDownLatch(1);
        CountDownLatch allowResolveReturn = new CountDownLatch(1);
        AtomicInteger releaseCalls = new AtomicInteger();
        DesktopSessionCoordinator.ManagedXvncEndpoint createdEndpoint = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5925, 25, 61025L, SecretValue.of("racepass"), "/tmp/.opermand-vnc-race01"
        );

        DesktopSessionCoordinator.ManagedXvncEndpointResolver resolver = new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override
            public boolean performsRemoteX11Preflight() {
                return true;
            }

            @Override
            public int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel) {
                return 5925;
            }

            @Override
            public DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(
                Target target,
                TargetRevision expectedRevision,
                String sessionId,
                CancelSource cancel
            ) {
                resolveEntered.countDown();
                awaitLatch(allowResolveReturn);
                return createdEndpoint;
            }

            @Override
            public void releaseEndpoint(
                Target target,
                TargetRevision targetRevision,
                DesktopSessionCoordinator.ManagedXvncEndpoint endpoint
            ) {
                releaseCalls.incrementAndGet();
            }
        };

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(xvncTarget),
            simpleForwarder(45961),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir),
            resolver
        );

        try (ExecutorService exec = Executors.newFixedThreadPool(1)) {
            try {
                Future<DesktopSessionSnapshot> openFuture = exec.submit(
                    () -> coordinator.open(OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-xvnc-race-0000001"))
                );
                assertThat(resolveEntered.await(5, TimeUnit.SECONDS)).isTrue();

                // Close all sessions while resolveEndpoint() is still in flight (managedEndpoint is still null)
                coordinator.closeAll();
                assertThat(releaseCalls.get()).isZero();

                // Let resolveEndpoint() return; open() must notice fresh.closed under ioLock and release the endpoint
                allowResolveReturn.countDown();
                assertThatThrownBy(() -> openFuture.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
                assertThat(releaseCalls.get()).isEqualTo(1);
                assertThat(leaseStore.countOpen()).isZero();
            } finally {
                allowResolveReturn.countDown();
                exec.shutdownNow();
                assertThat(exec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3557")
    @Test
    @DisplayName("open() does not block on slow remote Xvnc releaseEndpoint when reaping an expired session")
    void openDoesNotBlockOnSlowRemoteXvncTeardownOfExpiredSession(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget xvncTarget = resolvedXvncTarget("linux-xvnc-async", Toggle.ON);

        CountDownLatch releaseStarted = new CountDownLatch(1);
        CountDownLatch unblockRelease = new CountDownLatch(1);
        CountDownLatch releaseFinished = new CountDownLatch(1);
        AtomicInteger portSeq = new AtomicInteger(5930);

        DesktopSessionCoordinator.ManagedXvncEndpointResolver slowTeardownResolver =
            slowTeardownResolver(portSeq, releaseStarted, unblockRelease, releaseFinished);

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(xvncTarget),
            simpleForwarder(45962),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir),
            slowTeardownResolver
        );

        try {
            // Open first Xvnc session and advance clock past its absolute expiry
            DesktopSessionSnapshot first = coordinator.open(
                OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-xvnc-async-000001")
            );
            clock.advance(Duration.ofMinutes(20));

            // A second caller's open() must evict the expired session, expire its DB lease, and return immediately
            // WITHOUT waiting for unblockRelease on the slow remote SSH teardown!
            DesktopSessionSnapshot second = coordinator.open(
                OWNER_2, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-xvnc-async-000002")
            );
            assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
            assertThat(second.state()).isEqualTo(DesktopSessionState.OPEN);
            assertThat(leaseStore.findBySessionId(first.sessionId()))
                .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
            assertThat(releaseFinished.getCount()).isEqualTo(1L);
            assertThat(releaseStarted.await(5, TimeUnit.SECONDS)).isTrue();

            unblockRelease.countDown();
            assertThat(releaseFinished.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            unblockRelease.countDown();
            coordinator.closeAll();
        }

        // Direct lifecycle guard checks: null endpoint no-ops and post-shutdown async release skips cleanly
        DesktopEndpointLifecycle lifecycle = new DesktopEndpointLifecycle(
            _ -> new TargetLookup.Found(xvncTarget),
            simpleForwarder(45963),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            testSettings(tmpDir),
            slowTeardownResolver
        );
        lifecycle.releaseEndpointSync(xvncTarget.target(), xvncTarget.revision(), null, "s-null");
        lifecycle.releaseEndpointAsync(xvncTarget.target(), xvncTarget.revision(), null, "s-null");
        lifecycle.shutdown();
        lifecycle.releaseEndpointAsync(
            xvncTarget.target(),
            xvncTarget.revision(),
            new DesktopSessionCoordinator.ManagedXvncEndpoint(5940, 40, 75940L, null, "/tmp/.opermand-vnc-shut"),
            "s-after-shut"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3558")
    @Test
    @DisplayName("openTransport concurrent explicit close classifies DESKTOP_CLOSED with CLOSED lease while concurrent expiration classifies DESKTOP_EXPIRED with EXPIRED lease")
    void openTransportDistinguishesConcurrentCloseFromExpirationAndPersistsMatchingLeaseState(@TempDir Path tmpDir) throws Exception {
        ResolvedTarget rfb = resolvedRfbTarget("rfb-open-race", 5901, Toggle.ON);

        // 1. Concurrent explicit close() during openTransport(), even when cleanupFailedOpen() reaches the DB before close()'s own closeQuietly()
        MutableClock closeClock = new MutableClock();
        InMemoryLeaseStore backingCloseStore = new InMemoryLeaseStore();
        AtomicInteger closeRaceExpireCalls = new AtomicInteger();
        CountDownLatch inOpenTransport = new CountDownLatch(1);
        CountDownLatch closeDisposedSession = new CountDownLatch(1);
        CountDownLatch openFinishedCleanup = new CountDownLatch(1);
        AtomicBoolean delayFirstCloseWrite = new AtomicBoolean(true);
        DesktopLeaseStore racingCloseStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return backingCloseStore.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return backingCloseStore.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                backingCloseStore.insert(record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                if (delayFirstCloseWrite.compareAndSet(true, false)) {
                    // Signal open() to resume right after close() disposed the live session and before close() writes to DB
                    closeDisposedSession.countDown();
                    awaitLatch(openFinishedCleanup);
                }
                return backingCloseStore.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                closeRaceExpireCalls.incrementAndGet();
                return backingCloseStore.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return backingCloseStore.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return backingCloseStore.listOpen();
            }

            @Override
            public long countOpen() {
                return backingCloseStore.countOpen();
            }
        };
        FakeRfbClient lateCloseClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator closeCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(racingCloseStore, digester, closeClock),
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45971),
            (_, _, _, _) -> {
                inOpenTransport.countDown();
                awaitLatch(closeDisposedSession);
                return lateCloseClient;
            },
            new OwnedForwardRegistry(classifier, closeClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            closeClock,
            testSettings(tmpDir)
        );
        RequestKey closeKey = new RequestKey("op-open-race-close-01");
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            try {
                Future<DesktopFailureException> openResult = exec.submit(() -> {
                    try {
                        closeCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), closeKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    } finally {
                        openFinishedCleanup.countDown();
                    }
                });
                awaitLatch(inOpenTransport);
                DesktopLeaseRecord inserted = backingCloseStore.findByOperationKey(closeKey).orElseThrow();
                CloseResult closeResult = closeCoord.close(OWNER_1, inserted.sessionId(), inserted.epoch());
                assertThat(closeResult.session().state()).isEqualTo(DesktopSessionState.CLOSED);

                DesktopFailureException openEx = openResult.get(5, TimeUnit.SECONDS);
                assertThat(openEx).isNotNull();
                assertThat(openEx.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED);
                assertThat(lateCloseClient.closed).isTrue();
                assertThat(closeRaceExpireCalls.get()).isZero();
                assertThat(backingCloseStore.findByOperationKey(closeKey))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));
            } finally {
                closeDisposedSession.countDown();
                openFinishedCleanup.countDown();
                closeCoord.closeAll();
            }
        }

        // 2. Concurrent closeAll() during openTransport() -> DESKTOP_CLOSED and CLOSED lease with zero expireIfOpen calls
        MutableClock closeAllClock = new MutableClock();
        InMemoryLeaseStore backingCloseAllStore = new InMemoryLeaseStore();
        AtomicInteger closeAllExpireCalls = new AtomicInteger();
        DesktopLeaseStore countingCloseAllStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return backingCloseAllStore.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return backingCloseAllStore.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                backingCloseAllStore.insert(record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                return backingCloseAllStore.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                closeAllExpireCalls.incrementAndGet();
                return backingCloseAllStore.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return backingCloseAllStore.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return backingCloseAllStore.listOpen();
            }

            @Override
            public long countOpen() {
                return backingCloseAllStore.countOpen();
            }
        };
        AtomicReference<DesktopSessionCoordinator> closeAllCoordRef = new AtomicReference<>();
        FakeRfbClient lateCloseAllClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator closeAllCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(countingCloseAllStore, digester, closeAllClock),
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45972),
            (_, _, _, _) -> {
                closeAllCoordRef.get().closeAll();
                return lateCloseAllClient;
            },
            new OwnedForwardRegistry(classifier, closeAllClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            closeAllClock,
            testSettings(tmpDir)
        );
        closeAllCoordRef.set(closeAllCoord);
        RequestKey closeAllKey = new RequestKey("op-open-race-all-0001");
        assertDesktopError(
            () -> closeAllCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), closeAllKey),
            DesktopErrorCode.DESKTOP_CLOSED
        );
        assertThat(lateCloseAllClient.closed).isTrue();
        assertThat(closeAllExpireCalls.get()).isZero();
        assertThat(backingCloseAllStore.findByOperationKey(closeAllKey))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 3. Concurrent reapExpiredSessions() during openTransport() -> DESKTOP_EXPIRED and EXPIRED lease
        MutableClock reapClock = new MutableClock();
        InMemoryLeaseStore reapStore = new InMemoryLeaseStore();
        AtomicReference<DesktopSessionCoordinator> reapCoordRef = new AtomicReference<>();
        FakeRfbClient lateReapClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator reapCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(reapStore, digester, reapClock),
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45973),
            (_, _, _, _) -> {
                reapClock.advance(Duration.ofMinutes(20));
                assertThat(reapCoordRef.get().reapExpiredSessions()).isEqualTo(1);
                return lateReapClient;
            },
            new OwnedForwardRegistry(classifier, reapClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            reapClock,
            testSettings(tmpDir)
        );
        reapCoordRef.set(reapCoord);
        RequestKey reapKey = new RequestKey("op-open-race-exp-0001");
        try {
            assertDesktopError(
                () -> reapCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), reapKey),
                DesktopErrorCode.DESKTOP_EXPIRED
            );
            assertThat(lateReapClient.closed).isTrue();
            assertThat(reapStore.findByOperationKey(reapKey))
                .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
        } finally {
            reapCoord.closeAll();
        }

        // 4. Lease expires during openTransport() even before reapExpiredSessions() runs -> DESKTOP_EXPIRED and EXPIRED lease
        MutableClock directExpClock = new MutableClock();
        InMemoryLeaseStore directExpStore = new InMemoryLeaseStore();
        FakeRfbClient lateDirectExpClient = new FakeRfbClient(classifier);
        DesktopSessionCoordinator directExpCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(directExpStore, digester, directExpClock),
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45974),
            (_, _, _, _) -> {
                directExpClock.advance(Duration.ofMinutes(20));
                return lateDirectExpClient;
            },
            new OwnedForwardRegistry(classifier, directExpClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            directExpClock,
            testSettings(tmpDir)
        );
        RequestKey directExpKey = new RequestKey("op-open-race-ttl-0001");
        try {
            assertDesktopError(
                () -> directExpCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), directExpKey),
                DesktopErrorCode.DESKTOP_EXPIRED
            );
            assertThat(lateDirectExpClient.closed).isTrue();
            assertThat(directExpStore.findByOperationKey(directExpKey))
                .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
        } finally {
            directExpCoord.closeAll();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3559")
    @Test
    @DisplayName("DesktopLeaseSynchronizer logs expected RequestRefusedException at DEBUG and unexpected store RuntimeException at WARN with stack")
    void leaseSynchronizerLogsExpectedRefusalAtDebugAndUnexpectedErrorsAtWarnWithException(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        DesktopLeaseStore failingStore = new DesktopLeaseStore() {
            private final InMemoryLeaseStore delegate = new InMemoryLeaseStore();

            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return delegate.findByOperationKey(operationKey);
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                if ("boom-session".equals(sessionId)) {
                    throw new IllegalStateException("database connection lost");
                }
                return delegate.findBySessionId(sessionId);
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                delegate.insert(record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                return delegate.closeIfOpen(sessionId, expectedVersion, closedAt);
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                return delegate.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return delegate.expireAllOpen(expiredAt);
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return delegate.listOpen();
            }

            @Override
            public long countOpen() {
                return delegate.countOpen();
            }
        };
        DesktopLeaseSynchronizer sync = new DesktopLeaseSynchronizer(
            new DesktopLeaseService(failingStore, digester, clock),
            classifier,
            clock,
            testSettings(tmpDir)
        );
        Logger syncLogger = (Logger) LoggerFactory.getLogger(DesktopLeaseSynchronizer.class);
        Level previousLevel = syncLogger.getLevel();
        syncLogger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        syncLogger.addAppender(appender);
        try {
            // Expected RequestRefusedException (absent lease -> DESKTOP_NOT_FOUND) logs at DEBUG with full throwable, not WARN
            sync.closeQuietly("missing-session", 1L);
            assertThat(appender.list).noneMatch(e -> e.getLevel() == Level.WARN);
            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.DEBUG
                && e.getFormattedMessage().contains("DESKTOP_NOT_FOUND")
                && e.getThrowableProxy() != null);

            // Unexpected store RuntimeException logs at WARN with the full throwable attached
            sync.closeQuietly("boom-session", 1L);
            sync.expireQuietly("boom-session");
            List<ILoggingEvent> warns = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(2);
            assertThat(warns.get(0).getThrowableProxy()).isNotNull();
            assertThat(warns.get(0).getThrowableProxy().getMessage()).isEqualTo("database connection lost");
            assertThat(warns.get(1).getThrowableProxy()).isNotNull();
            assertThat(warns.get(1).getThrowableProxy().getMessage()).isEqualTo("database connection lost");
        } finally {
            syncLogger.detachAppender(appender);
            syncLogger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3560")
    @Test
    @DisplayName("open cleans up unreserved leases on admission refusal or immediate expiration and joins concurrent same-key opens")
    void openCleansUpUnreservedLeasesAndJoinsConcurrentSameOperationKey(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        ResolvedTarget targetA = resolvedRfbTarget("linux-clean-a", 5901, Toggle.ON);
        ResolvedTarget targetB = resolvedRfbTarget("linux-clean-b", 5902, Toggle.ON);
        Map<TargetId, TargetLookup> targets = Map.of(
            targetA.target().id(), new TargetLookup.Found(targetA),
            targetB.target().id(), new TargetLookup.Found(targetB)
        );
        TargetSource targetSource = id -> targets.getOrDefault(id, new TargetLookup.NotRegistered(id));

        // 1. Pre-reserve lease expiration (clock advances right after lease insert) transitions DB lease to EXPIRED with 0 OPEN rows
        InMemoryLeaseStore expiryBackingStore = new InMemoryLeaseStore();
        DesktopLeaseStore expireAfterInsertStore = new DesktopLeaseStore() {
            @Override public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) { return expiryBackingStore.findByOperationKey(operationKey); }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return expiryBackingStore.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) {
                expiryBackingStore.insert(record);
                clock.advance(Duration.ofHours(2));
            }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return expiryBackingStore.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return expiryBackingStore.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return expiryBackingStore.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return expiryBackingStore.listOpen(); }
            @Override public long countOpen() { return expiryBackingStore.countOpen(); }
        };
        DesktopSessionCoordinator expiryCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(expireAfterInsertStore, digester, clock),
            targetSource,
            simpleForwarder(43101),
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        RequestKey expiredOpenKey = new RequestKey("op-pre-reserve-exp-1");
        assertDesktopError(
            () -> expiryCoord.open(OWNER_1, targetA.target().id(), targetA.revision(), expiredOpenKey),
            DesktopErrorCode.DESKTOP_EXPIRED
        );
        assertThat(expiryBackingStore.countOpen()).isZero();
        assertThat(expiryBackingStore.findByOperationKey(expiredOpenKey))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

        // 2. Concurrent open() with the same operationKey racing between sessions.get() and reserveLiveSlotOrJoin()
        //    must join the winner inside admissionLock without throwing DESKTOP_RESOURCE_BUSY or closing the DB lease
        clock.advance(Duration.ofMinutes(1));
        InMemoryLeaseStore raceBackingStore = new InMemoryLeaseStore();
        CountDownLatch threadOnePastSessionsGet = new CountDownLatch(1);
        CountDownLatch allowThreadOneToReserve = new CountDownLatch(1);
        CountDownLatch threadTwoPastSessionsGet = new CountDownLatch(1);
        CountDownLatch allowThreadTwoToReserve = new CountDownLatch(1);
        CountDownLatch threadOneInTransport = new CountDownLatch(1);
        CountDownLatch allowTransportFinish = new CountDownLatch(1);
        AtomicReference<Thread> threadOneRef = new AtomicReference<>();
        AtomicReference<Thread> threadTwoRef = new AtomicReference<>();
        AtomicBoolean threadOneInserted = new AtomicBoolean();
        AtomicBoolean threadTwoFound = new AtomicBoolean();
        AtomicBoolean threadOneGated = new AtomicBoolean();
        AtomicBoolean threadTwoGated = new AtomicBoolean();

        Clock raceClock = new Clock() {
            @Override public ZoneId getZone() { return clock.getZone(); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() {
                Instant now = clock.instant();
                Thread current = Thread.currentThread();
                if (current == threadOneRef.get() && threadOneInserted.get() && threadOneGated.compareAndSet(false, true)) {
                    threadOnePastSessionsGet.countDown();
                    awaitLatch(allowThreadOneToReserve);
                } else if (current == threadTwoRef.get() && threadTwoFound.get() && threadTwoGated.compareAndSet(false, true)) {
                    threadTwoPastSessionsGet.countDown();
                    awaitLatch(allowThreadTwoToReserve);
                }
                return now;
            }
        };
        DesktopLeaseStore sameKeyRaceStore = new DesktopLeaseStore() {
            @Override public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = raceBackingStore.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == threadTwoRef.get()) {
                    threadTwoFound.set(true);
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return raceBackingStore.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) {
                raceBackingStore.insert(record);
                if (Thread.currentThread() == threadOneRef.get()) {
                    threadOneInserted.set(true);
                }
            }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return raceBackingStore.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return raceBackingStore.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return raceBackingStore.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return raceBackingStore.listOpen(); }
            @Override public long countOpen() { return raceBackingStore.countOpen(); }
        };
        DesktopSessionCoordinator raceCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(sameKeyRaceStore, digester, clock),
            targetSource,
            simpleForwarder(43102),
            (_, _, _, _) -> {
                threadOneInTransport.countDown();
                awaitLatch(allowTransportFinish);
                return new FakeRfbClient(classifier);
            },
            new OwnedForwardRegistry(classifier, raceClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            raceClock,
            testSettings(tmpDir)
        );

        RequestKey sharedKey = new RequestKey("op-same-key-race-001");
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<DesktopSessionSnapshot> first = pool.submit(() -> {
                threadOneRef.set(Thread.currentThread());
                return raceCoord.open(OWNER_1, targetA.target().id(), targetA.revision(), sharedKey);
            });
            awaitLatch(threadOnePastSessionsGet);

            Future<DesktopSessionSnapshot> second = pool.submit(() -> {
                threadTwoRef.set(Thread.currentThread());
                return raceCoord.open(OWNER_1, targetA.target().id(), targetA.revision(), sharedKey);
            });
            awaitLatch(threadTwoPastSessionsGet);

            allowThreadOneToReserve.countDown();
            awaitLatch(threadOneInTransport);
            allowThreadTwoToReserve.countDown();
            allowTransportFinish.countDown();

            DesktopSessionSnapshot snap1 = first.get(5, TimeUnit.SECONDS);
            DesktopSessionSnapshot snap2 = second.get(5, TimeUnit.SECONDS);
            assertThat(snap2.sessionId()).isEqualTo(snap1.sessionId());
            assertThat(raceBackingStore.countOpen()).isEqualTo(1L);

            // Admission refusals on busy target and per-owner capacity leave zero leaked OPEN leases; closing winner leaves 0 OPEN
            assertDesktopError(
                () -> raceCoord.open(OWNER_2, targetA.target().id(), targetA.revision(), new RequestKey("op-busy-clean-000001")),
                DesktopErrorCode.DESKTOP_RESOURCE_BUSY
            );
            assertDesktopError(
                () -> raceCoord.open(OWNER_1, targetB.target().id(), targetB.revision(), new RequestKey("op-cap-clean-0000001")),
                DesktopErrorCode.DESKTOP_CAPACITY
            );
            assertThat(raceBackingStore.countOpen()).isEqualTo(1L);

            raceCoord.close(OWNER_1, snap1.sessionId(), snap1.epoch());
            assertThat(raceBackingStore.countOpen()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3561")
    @Test
    @DisplayName("concurrent same-key open never resurrects a closed or idle-reaped lease")
    void concurrentSameKeyOpenNeverResurrectsClosedOrIdleReapedLease(@TempDir Path tmpDir) throws Exception {
        ResolvedTarget rfb = resolvedRfbTarget("linux-no-resurrect", 5901, Toggle.ON);
        TargetSource targetSource = _ -> new TargetLookup.Found(rfb);

        // Case A: open(sameKey) paused after findByOperationKey() while close() completes -> DESKTOP_STALE_LEASE
        MutableClock closeClock = new MutableClock();
        InMemoryLeaseStore closeBacking = new InMemoryLeaseStore();
        AtomicInteger closeForwardOpens = new AtomicInteger();
        AtomicReference<Thread> closeSecondThread = new AtomicReference<>();
        CountDownLatch closeSecondFound = new CountDownLatch(1);
        CountDownLatch releaseCloseSecond = new CountDownLatch(1);
        DesktopLeaseStore closeBarrierStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = closeBacking.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == closeSecondThread.get()) {
                    closeSecondFound.countDown();
                    awaitLatch(releaseCloseSecond);
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return closeBacking.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) { closeBacking.insert(record); }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return closeBacking.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return closeBacking.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return closeBacking.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return closeBacking.listOpen(); }
            @Override public long countOpen() { return closeBacking.countOpen(); }
        };
        DesktopSessionCoordinator closeCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(closeBarrierStore, digester, closeClock),
            targetSource,
            (req, ctrl) -> {
                closeForwardOpens.incrementAndGet();
                return simpleForwarder(43201).open(req, ctrl);
            },
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, closeClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            closeClock,
            testSettings(tmpDir)
        );
        RequestKey closeKey = new RequestKey("op-no-resurrect-cls-1");
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            try {
                DesktopSessionSnapshot first = closeCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), closeKey);
                assertThat(closeForwardOpens.get()).isEqualTo(1);
                assertThat(closeBacking.countOpen()).isEqualTo(1L);

                Future<DesktopFailureException> secondOpen = exec.submit(() -> {
                    closeSecondThread.set(Thread.currentThread());
                    try {
                        closeCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), closeKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(closeSecondFound);

                CloseResult closed = closeCoord.close(OWNER_1, first.sessionId(), first.epoch());
                assertThat(closed.session().state()).isEqualTo(DesktopSessionState.CLOSED);
                assertThat(closeBacking.countOpen()).isZero();
                releaseCloseSecond.countDown();

                DesktopFailureException secondFailure = secondOpen.get(5, TimeUnit.SECONDS);
                assertThat(secondFailure).isNotNull();
                assertThat(secondFailure.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE);
                assertThat(closeCoord.activeSessionCount()).isZero();
                assertThat(closeForwardOpens.get()).isEqualTo(1);
                assertThat(closeBacking.countOpen()).isZero();
                assertThat(closeBacking.findBySessionId(first.sessionId()))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));
            } finally {
                releaseCloseSecond.countDown();
                closeCoord.closeAll();
            }
        }

        // Case B: open(sameKey) paused after findByOperationKey() while idle reapExpiredSessions() completes -> DESKTOP_EXPIRED
        MutableClock idleClock = new MutableClock();
        InMemoryLeaseStore idleBacking = new InMemoryLeaseStore();
        AtomicInteger idleForwardOpens = new AtomicInteger();
        AtomicReference<Thread> idleSecondThread = new AtomicReference<>();
        CountDownLatch idleSecondFound = new CountDownLatch(1);
        CountDownLatch releaseIdleSecond = new CountDownLatch(1);
        DesktopLeaseStore idleBarrierStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = idleBacking.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == idleSecondThread.get()) {
                    idleSecondFound.countDown();
                    awaitLatch(releaseIdleSecond);
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return idleBacking.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) { idleBacking.insert(record); }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return idleBacking.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return idleBacking.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return idleBacking.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return idleBacking.listOpen(); }
            @Override public long countOpen() { return idleBacking.countOpen(); }
        };
        DesktopSessionCoordinator idleCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(idleBarrierStore, digester, idleClock),
            targetSource,
            (req, ctrl) -> {
                idleForwardOpens.incrementAndGet();
                return simpleForwarder(43202).open(req, ctrl);
            },
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, idleClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            idleClock,
            testSettings(tmpDir)
        );
        RequestKey idleKey = new RequestKey("op-no-resurrect-idl-1");
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            try {
                DesktopSessionSnapshot first = idleCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), idleKey);
                assertThat(idleForwardOpens.get()).isEqualTo(1);
                assertThat(idleBacking.countOpen()).isEqualTo(1L);

                Future<DesktopFailureException> secondOpen = exec.submit(() -> {
                    idleSecondThread.set(Thread.currentThread());
                    try {
                        idleCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), idleKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(idleSecondFound);

                // Advance past idleTtl (2m) while staying well below leaseTtl (15m)
                idleClock.advance(Duration.ofMinutes(3));
                assertThat(idleCoord.reapExpiredSessions()).isEqualTo(1);
                assertThat(idleBacking.countOpen()).isZero();
                releaseIdleSecond.countDown();

                DesktopFailureException secondFailure = secondOpen.get(5, TimeUnit.SECONDS);
                assertThat(secondFailure).isNotNull();
                assertThat(secondFailure.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED);
                assertThat(idleCoord.activeSessionCount()).isZero();
                assertThat(idleForwardOpens.get()).isEqualTo(1);
                assertThat(idleBacking.countOpen()).isZero();
                assertThat(idleBacking.findBySessionId(first.sessionId()))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
            } finally {
                releaseIdleSecond.countDown();
                idleCoord.closeAll();
            }
        }

        // Case C: open(sameKey) resumes AFTER disposeLocked removed session from memory and BEFORE reaper persists EXPIRED to DB
        MutableClock windowClock = new MutableClock();
        InMemoryLeaseStore windowBacking = new InMemoryLeaseStore();
        AtomicInteger windowForwardOpens = new AtomicInteger();
        AtomicInteger windowCloseCalls = new AtomicInteger();
        AtomicReference<Thread> windowSecondThread = new AtomicReference<>();
        AtomicBoolean delayFirstExpire = new AtomicBoolean(true);
        CountDownLatch windowSecondFound = new CountDownLatch(1);
        CountDownLatch releaseWindowSecond = new CountDownLatch(1);
        CountDownLatch windowSecondFinished = new CountDownLatch(1);
        DesktopLeaseStore windowBarrierStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = windowBacking.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == windowSecondThread.get()) {
                    windowSecondFound.countDown();
                    awaitLatch(releaseWindowSecond);
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return windowBacking.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) { windowBacking.insert(record); }
            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                windowCloseCalls.incrementAndGet();
                return windowBacking.closeIfOpen(sessionId, expectedVersion, closedAt);
            }
            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                if (delayFirstExpire.compareAndSet(true, false)) {
                    releaseWindowSecond.countDown();
                    awaitLatch(windowSecondFinished);
                }
                return windowBacking.expireIfOpen(sessionId, expectedVersion, expiredAt);
            }
            @Override public int expireAllOpen(Instant expiredAt) { return windowBacking.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return windowBacking.listOpen(); }
            @Override public long countOpen() { return windowBacking.countOpen(); }
        };
        DesktopSessionCoordinator windowCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(windowBarrierStore, digester, windowClock),
            targetSource,
            (req, ctrl) -> {
                windowForwardOpens.incrementAndGet();
                return simpleForwarder(43203).open(req, ctrl);
            },
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, windowClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            windowClock,
            testSettings(tmpDir)
        );
        RequestKey windowKey = new RequestKey("op-no-resurrect-win-1");
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            try {
                DesktopSessionSnapshot first = windowCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), windowKey);
                Future<DesktopFailureException> secondOpen = exec.submit(() -> {
                    windowSecondThread.set(Thread.currentThread());
                    try {
                        windowCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), windowKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    } finally {
                        windowSecondFinished.countDown();
                    }
                });
                awaitLatch(windowSecondFound);

                windowClock.advance(Duration.ofMinutes(3));
                assertThat(windowCoord.reapExpiredSessions()).isEqualTo(1);

                DesktopFailureException secondFailure = secondOpen.get(5, TimeUnit.SECONDS);
                assertThat(secondFailure).isNotNull();
                assertThat(secondFailure.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED);
                assertThat(windowCoord.activeSessionCount()).isZero();
                assertThat(windowForwardOpens.get()).isEqualTo(1);
                assertThat(windowCloseCalls.get()).isZero();
                assertThat(windowBacking.countOpen()).isZero();
                assertThat(windowBacking.findBySessionId(first.sessionId()))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));
            } finally {
                releaseWindowSecond.countDown();
                windowSecondFinished.countDown();
                windowCoord.closeAll();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3562")
    @Test
    @DisplayName("bounded retired-session eviction falls back to persistent lease verification and admission refusal retires unreserved leases")
    void boundedRetiredSessionEvictionFallsBackToPersistentLeaseVerificationAndUnreservedRefusalRetiresLease(@TempDir Path tmpDir) throws Exception {
        ResolvedTarget rfb = resolvedRfbTarget("linux-evict-verify", 5901, Toggle.ON);
        TargetSource targetSource = _ -> new TargetLookup.Found(rfb);
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore backingStore = new InMemoryLeaseStore();
        AtomicInteger forwardOpens = new AtomicInteger();
        AtomicReference<Thread> pausedThread = new AtomicReference<>();
        AtomicReference<CountDownLatch> foundLatch = new AtomicReference<>();
        AtomicReference<CountDownLatch> releaseLatch = new AtomicReference<>();

        DesktopLeaseStore barrierStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = backingStore.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == pausedThread.get()) {
                    foundLatch.get().countDown();
                    awaitLatch(releaseLatch.get());
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return backingStore.findBySessionId(sessionId); }
            @Override public void insert(DesktopLeaseRecord record) { backingStore.insert(record); }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return backingStore.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return backingStore.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return backingStore.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return backingStore.listOpen(); }
            @Override public long countOpen() { return backingStore.countOpen(); }
        };

        DesktopLeaseService leaseService = new DesktopLeaseService(barrierStore, digester, clock);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            targetSource,
            (req, ctrl) -> {
                forwardOpens.incrementAndGet();
                return simpleForwarder(43204).open(req, ctrl);
            },
            (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir),
            (_, _, _) -> 5901,
            1
        );

        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            try {
                // 1. Evict CLOSED session S1 from bounded retiredSessions (capacity=1) -> DB verification rejects with DESKTOP_STALE_LEASE before opening a forward
                RequestKey key1 = new RequestKey("op-evict-closed-0001");
                DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), key1);
                CountDownLatch found1 = new CountDownLatch(1);
                CountDownLatch release1 = new CountDownLatch(1);
                foundLatch.set(found1);
                releaseLatch.set(release1);
                Future<DesktopFailureException> staleResurrect = exec.submit(() -> {
                    pausedThread.set(Thread.currentThread());
                    try {
                        coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), key1);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(found1);
                coordinator.close(OWNER_1, s1.sessionId(), s1.epoch());
                DesktopSessionSnapshot evictor1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-evict-filler-0001"));
                coordinator.close(OWNER_1, evictor1.sessionId(), evictor1.epoch());
                assertThat(forwardOpens.get()).isEqualTo(2);
                release1.countDown();

                DesktopFailureException staleEx = staleResurrect.get(5, TimeUnit.SECONDS);
                assertThat(staleEx).isNotNull();
                assertThat(staleEx.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE);
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(forwardOpens.get()).isEqualTo(2);
                assertThat(backingStore.countOpen()).isZero();

                // 2. Evict EXPIRED session S2 from bounded retiredSessions (capacity=1) -> DB verification rejects with DESKTOP_EXPIRED before opening a forward
                RequestKey key2 = new RequestKey("op-evict-expired-001");
                DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), key2);
                CountDownLatch found2 = new CountDownLatch(1);
                CountDownLatch release2 = new CountDownLatch(1);
                foundLatch.set(found2);
                releaseLatch.set(release2);
                Future<DesktopFailureException> expiredResurrect = exec.submit(() -> {
                    pausedThread.set(Thread.currentThread());
                    try {
                        coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), key2);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(found2);
                clock.advance(Duration.ofMinutes(3));
                assertThat(coordinator.reapExpiredSessions()).isEqualTo(1);
                DesktopSessionSnapshot evictor2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-evict-filler-0002"));
                coordinator.close(OWNER_1, evictor2.sessionId(), evictor2.epoch());
                assertThat(forwardOpens.get()).isEqualTo(4);
                release2.countDown();

                DesktopFailureException expiredEx = expiredResurrect.get(5, TimeUnit.SECONDS);
                assertThat(expiredEx).isNotNull();
                assertThat(expiredEx.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED);
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(forwardOpens.get()).isEqualTo(4);
                assertThat(backingStore.countOpen()).isZero();
                assertThat(backingStore.findBySessionId(s2.sessionId()))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED));

                // 3. Concurrent open(sameKey) after admission refusal retires unreserved lease -> sibling cannot resurrect after target frees
                DesktopSessionSnapshot holder = coordinator.open(OWNER_2, rfb.target().id(), rfb.revision(), new RequestKey("op-evict-holder-0001"));
                RequestKey busyKey = new RequestKey("op-evict-busy-key-01");
                DesktopLeaseRecord preInserted = leaseService.open(busyKey, new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(), DesktopLeaseBackend.RFB);
                CountDownLatch found3 = new CountDownLatch(1);
                CountDownLatch release3 = new CountDownLatch(1);
                foundLatch.set(found3);
                releaseLatch.set(release3);
                Future<DesktopFailureException> siblingAfterBusy = exec.submit(() -> {
                    pausedThread.set(Thread.currentThread());
                    try {
                        coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), busyKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(found3);

                assertDesktopError(
                    () -> coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), busyKey),
                    DesktopErrorCode.DESKTOP_RESOURCE_BUSY
                );
                coordinator.close(OWNER_2, holder.sessionId(), holder.epoch());
                release3.countDown();

                DesktopFailureException busySiblingEx = siblingAfterBusy.get(5, TimeUnit.SECONDS);
                assertThat(busySiblingEx).isNotNull();
                assertThat(busySiblingEx.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE);
                assertThat(coordinator.activeSessionCount()).isZero();
                assertThat(backingStore.countOpen()).isZero();
                assertThat(backingStore.findBySessionId(preInserted.sessionId()))
                    .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));
            } finally {
                if (releaseLatch.get() != null) {
                    releaseLatch.get().countDown();
                }
                coordinator.closeAll();
            }
        }

        // 4. Direct DesktopLeaseSynchronizer.verifyOpenLease boundary checks (absent, epoch mismatch, CLOSED, EXPIRED, overdue OPEN, valid OPEN)
        MutableClock syncClock = new MutableClock();
        InMemoryLeaseStore syncStore = new InMemoryLeaseStore();
        DesktopLeaseService syncLeaseService = new DesktopLeaseService(syncStore, digester, syncClock);
        DesktopLeaseSynchronizer synchronizer = new DesktopLeaseSynchronizer(syncLeaseService, classifier, syncClock, testSettings(tmpDir));

        assertDesktopError(() -> synchronizer.verifyOpenLease("missing-session", 1L), DesktopErrorCode.DESKTOP_STALE_LEASE);

        DesktopLeaseRecord openLease = syncLeaseService.open(
            new RequestKey("op-verify-sync-00001"), new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(), DesktopLeaseBackend.RFB
        );
        synchronizer.verifyOpenLease(openLease.sessionId(), openLease.epoch());
        assertDesktopError(() -> synchronizer.verifyOpenLease(openLease.sessionId(), openLease.epoch() + 1L), DesktopErrorCode.DESKTOP_STALE_LEASE);

        syncLeaseService.close(openLease.sessionId(), openLease.epoch());
        assertDesktopError(() -> synchronizer.verifyOpenLease(openLease.sessionId(), openLease.epoch()), DesktopErrorCode.DESKTOP_STALE_LEASE);

        DesktopLeaseRecord expiredLease = syncLeaseService.open(
            new RequestKey("op-verify-sync-00002"), new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(), DesktopLeaseBackend.RFB
        );
        syncLeaseService.expireIfOpen(expiredLease.sessionId());
        assertDesktopError(() -> synchronizer.verifyOpenLease(expiredLease.sessionId(), expiredLease.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        DesktopLeaseRecord overdueLease = syncLeaseService.open(
            new RequestKey("op-verify-sync-00003"), new OwnerId(OWNER_1), rfb.target().id(), rfb.revision(), DesktopLeaseBackend.RFB, Duration.ofMinutes(1)
        );
        syncClock.advance(Duration.ofMinutes(2));
        assertDesktopError(() -> synchronizer.verifyOpenLease(overdueLease.sessionId(), overdueLease.epoch()), DesktopErrorCode.DESKTOP_EXPIRED);

        // 5. cleanupUnreservedLease leaves an already-reserved live session untouched when a racing sibling fails pre-reserve
        MutableClock keepLiveClock = new MutableClock();
        InMemoryLeaseStore keepLiveBacking = new InMemoryLeaseStore();
        AtomicReference<Thread> keepFirstThread = new AtomicReference<>();
        AtomicReference<Thread> keepSecondThread = new AtomicReference<>();
        AtomicBoolean keepFirstInserted = new AtomicBoolean();
        AtomicBoolean keepSecondFound = new AtomicBoolean();
        AtomicBoolean keepFirstGated = new AtomicBoolean();
        AtomicBoolean keepSecondGated = new AtomicBoolean();
        CountDownLatch keepFirstPastGet = new CountDownLatch(1);
        CountDownLatch keepAllowFirstReserve = new CountDownLatch(1);
        CountDownLatch keepSecondPastGet = new CountDownLatch(1);
        CountDownLatch keepAllowSecondResume = new CountDownLatch(1);
        CountDownLatch keepFirstInTransport = new CountDownLatch(1);
        CountDownLatch keepAllowTransportFinish = new CountDownLatch(1);
        Clock keepLiveRaceClock = new Clock() {
            @Override public ZoneId getZone() { return keepLiveClock.getZone(); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override
            public Instant instant() {
                Thread current = Thread.currentThread();
                if (current == keepFirstThread.get() && keepFirstInserted.get() && keepFirstGated.compareAndSet(false, true)) {
                    keepFirstPastGet.countDown();
                    awaitLatch(keepAllowFirstReserve);
                } else if (current == keepSecondThread.get() && keepSecondFound.get() && keepSecondGated.compareAndSet(false, true)) {
                    keepSecondPastGet.countDown();
                    awaitLatch(keepAllowSecondResume);
                    return T0.plus(Duration.ofHours(1));
                }
                return keepLiveClock.instant();
            }
        };
        DesktopLeaseStore keepLiveStore = new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                Optional<DesktopLeaseRecord> found = keepLiveBacking.findByOperationKey(operationKey);
                if (found.isPresent() && Thread.currentThread() == keepSecondThread.get()) {
                    keepSecondFound.set(true);
                }
                return found;
            }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) { return keepLiveBacking.findBySessionId(sessionId); }
            @Override
            public void insert(DesktopLeaseRecord record) {
                keepLiveBacking.insert(record);
                if (Thread.currentThread() == keepFirstThread.get()) {
                    keepFirstInserted.set(true);
                }
            }
            @Override public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) { return keepLiveBacking.closeIfOpen(sessionId, expectedVersion, closedAt); }
            @Override public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) { return keepLiveBacking.expireIfOpen(sessionId, expectedVersion, expiredAt); }
            @Override public int expireAllOpen(Instant expiredAt) { return keepLiveBacking.expireAllOpen(expiredAt); }
            @Override public List<DesktopLeaseRecord> listOpen() { return keepLiveBacking.listOpen(); }
            @Override public long countOpen() { return keepLiveBacking.countOpen(); }
        };
        DesktopSessionCoordinator keepLiveCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(keepLiveStore, digester, keepLiveClock),
            targetSource,
            simpleForwarder(43205),
            (_, _, _, _) -> {
                keepFirstInTransport.countDown();
                awaitLatch(keepAllowTransportFinish);
                return new FakeRfbClient(classifier);
            },
            new OwnedForwardRegistry(classifier, keepLiveRaceClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            keepLiveRaceClock,
            testSettings(tmpDir)
        );
        RequestKey keepLiveKey = new RequestKey("op-keep-live-unres-1");
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<DesktopSessionSnapshot> first = pool.submit(() -> {
                    keepFirstThread.set(Thread.currentThread());
                    return keepLiveCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keepLiveKey);
                });
                awaitLatch(keepFirstPastGet);

                Future<DesktopFailureException> second = pool.submit(() -> {
                    keepSecondThread.set(Thread.currentThread());
                    try {
                        keepLiveCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), keepLiveKey);
                        return null;
                    } catch (DesktopFailureException ex) {
                        return ex;
                    }
                });
                awaitLatch(keepSecondPastGet);

                keepAllowFirstReserve.countDown();
                awaitLatch(keepFirstInTransport);
                keepAllowSecondResume.countDown();

                DesktopFailureException secondEx = second.get(5, TimeUnit.SECONDS);
                assertThat(secondEx).isNotNull();
                assertThat(secondEx.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED);
                assertThat(keepLiveBacking.countOpen()).isEqualTo(1L);

                keepAllowTransportFinish.countDown();
                DesktopSessionSnapshot winner = first.get(5, TimeUnit.SECONDS);
                assertThat(winner.state()).isEqualTo(DesktopSessionState.OPEN);
                assertThat(keepLiveCoord.activeSessionCount()).isEqualTo(1);
                assertThat(keepLiveBacking.countOpen()).isEqualTo(1L);
                keepLiveCoord.close(OWNER_1, winner.sessionId(), winner.epoch());
                assertThat(keepLiveBacking.countOpen()).isZero();
            } finally {
                keepAllowFirstReserve.countDown();
                keepAllowSecondResume.countDown();
                keepAllowTransportFinish.countDown();
                keepLiveCoord.closeAll();
            }
        }
    }

    private static RemoteForwarder simpleForwarder(int localPort) {
        return (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override
            public int localPort() {
                return localPort;
            }

            @Override
            public CleanupState release() {
                return CleanupState.COMPLETE;
            }
        });
    }

    private static void assertDesktopError(
        org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
        DesktopErrorCode expectedCode
    ) {
        assertThatThrownBy(call)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(expectedCode));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static void awaitThreadState(AtomicReference<Thread> threadRef, Thread.State expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread t = threadRef.get();
            if (t != null && t.getState() == expected) {
                return;
            }
            Thread.onSpinWait();
        }
        assertThat(threadRef.get()).isNotNull();
        assertThat(threadRef.get().getState()).isEqualTo(expected);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3563")
    @Test
    @org.junit.jupiter.api.Timeout(10)
    @DisplayName("Rejects hidden ownerId, drains concurrent closeAll callers behind leader, and cleans session state when teardown throws Error")
    void validatesHiddenOwnerDrainsConcurrentCloseAllAndCleansOnError(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        ResolvedTarget target = resolvedRfbTarget("alpha-hardening", 5901, Toggle.ON);
        TargetSource targetSource = id -> id.equals(target.target().id()) ? new TargetLookup.Found(target) : new TargetLookup.NotRegistered(id);
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        RemoteForwarder forwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 45920; }
                @Override public CleanupState release() { return CleanupState.COMPLETE; }
            });
        };
        CountDownLatch leaderEnteredClose = new CountDownLatch(1);
        CountDownLatch allowLeaderClose = new CountDownLatch(1);
        AtomicBoolean leaderFinishedClose = new AtomicBoolean();
        AtomicBoolean throwErrorOnRelease = new AtomicBoolean();
        RfbClientFactory factory = (_, _, _, _) -> {
            FakeRfbClient delegate = new FakeRfbClient(classifier);
            return new RfbClientPort() {
                @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                @Override public boolean isClosed() { return delegate.isClosed(); }

                @Override
                public boolean releaseHeldInputs() {
                    if (throwErrorOnRelease.get()) {
                        throw new AssertionError("simulated fatal error during releaseHeldInputs");
                    }
                    return delegate.releaseHeldInputs();
                }

                @Override
                public void close() {
                    if (!throwErrorOnRelease.get()) {
                        leaderEnteredClose.countDown();
                        awaitLatch(allowLeaderClose);
                        leaderFinishedClose.set(true);
                    }
                    delegate.close();
                }
            };
        };
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, factory,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir)
        );
        assertThatThrownBy(() -> coordinator.open("own\u200Ber", target.target().id(), target.revision(), new RequestKey("op-hidden-owner-01")))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_BINDING));

        coordinator.open(OWNER_1, target.target().id(), target.revision(), new RequestKey("op-closeall-leader-1"));
        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                Future<List<TeardownReceipt>> leader = exec.submit(coordinator::closeAll);
                assertThat(leaderEnteredClose.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> followerThread = new AtomicReference<>();
                AtomicBoolean leaderDoneWhenFollowerReturned = new AtomicBoolean();
                Future<List<TeardownReceipt>> follower = exec.submit(() -> {
                    followerThread.set(Thread.currentThread());
                    List<TeardownReceipt> res = coordinator.closeAll();
                    leaderDoneWhenFollowerReturned.set(leaderFinishedClose.get());
                    return res;
                });
                awaitThreadState(followerThread, Thread.State.TIMED_WAITING);
                assertThat(follower.isDone()).isFalse();
                allowLeaderClose.countDown();
                leader.get(5, TimeUnit.SECONDS);
                follower.get(5, TimeUnit.SECONDS);
                assertThat(leaderDoneWhenFollowerReturned.get()).isTrue();
                assertThat(coordinator.activeSessionCount()).isZero();
            } finally {
                allowLeaderClose.countDown();
                exec.shutdownNow();
            }
        }

        // Error during releaseHeldInputs must still close client, tear down forwards, release endpoint, and remove active session maps.
        InMemoryLeaseStore errStore = new InMemoryLeaseStore();
        OwnedForwardRegistry errRegistry = new OwnedForwardRegistry(classifier, clock);
        AtomicInteger errClientCloses = new AtomicInteger();
        AtomicInteger errFwdReleases = new AtomicInteger();
        AtomicInteger errEndpointReleases = new AtomicInteger();
        ResolvedTarget xvncTarget = resolvedXvncTarget("xvnc-error-cleanup", Toggle.ON);
        TargetSource xvncSource = id -> id.equals(xvncTarget.target().id()) ? new TargetLookup.Found(xvncTarget) : new TargetLookup.NotRegistered(id);
        RemoteForwarder errForwarder = (_, ctrl) -> {
            ctrl.guard().beforeDispatch();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 45921; }
                @Override public CleanupState release() {
                    errFwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        RfbClientFactory errFactory = (_, _, _, _) -> {
            FakeRfbClient delegate = new FakeRfbClient(classifier);
            return new RfbClientPort() {
                @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                @Override public boolean isClosed() { return delegate.isClosed(); }
                @Override public boolean releaseHeldInputs() {
                    throw new AssertionError("simulated fatal error during releaseHeldInputs");
                }
                @Override public void close() {
                    errClientCloses.incrementAndGet();
                    delegate.close();
                }
            };
        };
        DesktopSessionCoordinator.ManagedXvncEndpointResolver errResolver = new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override public boolean performsRemoteX11Preflight() { return true; }
            @Override public int resolveLoopbackRfbPort(Target t, String sid, CancelSource cs) { return 5921; }
            @Override public void releaseEndpoint(Target t, DesktopSessionCoordinator.ManagedXvncEndpoint ep) {
                errEndpointReleases.incrementAndGet();
            }
        };
        DesktopSessionCoordinator errCoordinator = new DesktopSessionCoordinator(
            new DesktopLeaseService(errStore, digester, clock), xvncSource, errForwarder, errFactory,
            errRegistry, new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir), errResolver
        );
        throwErrorOnRelease.set(true);
        DesktopSessionSnapshot snap = errCoordinator.open(OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-error-cleanup-01"));
        assertThatThrownBy(() -> errCoordinator.close(OWNER_1, snap.sessionId(), snap.epoch()))
            .isInstanceOf(AssertionError.class);
        assertThat(errCoordinator.activeSessionCount()).isZero();
        assertThat(errClientCloses.get()).isEqualTo(1);
        assertThat(errFwdReleases.get()).isEqualTo(1);
        assertThat(errRegistry.activeForwardCount(snap.sessionId())).isZero();
        assertThat(errEndpointReleases.get()).isEqualTo(1);

        // Error thrown by sendInput() also disposes the session and cleans up resources
        AtomicInteger inputErrCloses = new AtomicInteger();
        AtomicInteger inputErrFwds = new AtomicInteger();
        AtomicInteger inputErrEndpoints = new AtomicInteger();
        RemoteForwarder inputErrForwarder = (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
            @Override public int localPort() { return 46910; }
            @Override public CleanupState release() {
                inputErrFwds.incrementAndGet();
                return CleanupState.COMPLETE;
            }
        });
        RfbClientFactory inputErrFactory = (_, _, _, _) -> {
            FakeRfbClient delegate = new FakeRfbClient(classifier);
            return new RfbClientPort() {
                @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                @Override public void sendInput(DesktopActions actions) {
                    throw new AssertionError("simulated fatal error during sendInput");
                }
                @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                @Override public boolean isClosed() { return delegate.isClosed(); }
                @Override public boolean releaseHeldInputs() { return true; }
                @Override public void close() {
                    inputErrCloses.incrementAndGet();
                    delegate.close();
                }
            };
        };
        DesktopSessionCoordinator.ManagedXvncEndpointResolver inputErrResolver = new DesktopSessionCoordinator.ManagedXvncEndpointResolver() {
            @Override public boolean performsRemoteX11Preflight() { return true; }
            @Override public int resolveLoopbackRfbPort(Target t, String sid, CancelSource cs) { return 5922; }
            @Override public void releaseEndpoint(Target t, DesktopSessionCoordinator.ManagedXvncEndpoint ep) {
                inputErrEndpoints.incrementAndGet();
            }
        };
        DesktopSessionCoordinator inputErrCoordinator = new DesktopSessionCoordinator(
            new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock), xvncSource, inputErrForwarder, inputErrFactory,
            new OwnedForwardRegistry(classifier, clock), new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, testSettings(tmpDir), inputErrResolver
        );
        DesktopSessionSnapshot inputSnap = inputErrCoordinator.open(OWNER_1, xvncTarget.target().id(), xvncTarget.revision(), new RequestKey("op-error-input-01"));
        ObserveResult observed = inputErrCoordinator.observe(OWNER_1, inputSnap.sessionId(), inputSnap.epoch());
        assertThatThrownBy(() -> inputErrCoordinator.input(
            OWNER_1, inputSnap.sessionId(), inputSnap.epoch(),
            observed.frameId(), observed.geometryRevision(), 1L, "input-err-key-1",
            new DesktopActions(List.of(new DesktopAction.KeyAction(0x0061, true)))
        )).isInstanceOf(AssertionError.class).hasMessageContaining("sendInput");
        assertThat(inputErrCoordinator.activeSessionCount()).isZero();
        assertThat(inputErrCloses.get()).isEqualTo(1);
        assertThat(inputErrFwds.get()).isEqualTo(1);
        assertThat(inputErrEndpoints.get()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3564")
    @Test
    @org.junit.jupiter.api.Timeout(10)
    @DisplayName("closeAll propagates leader failure to concurrent followers and isolates teardown across remaining sessions")
    void closeAllPropagatesLeaderFailureToFollowersAndIsolatesSessionCleanup(@TempDir Path tmpDir) throws Exception {
        MutableClock clock = new MutableClock();
        ResolvedTarget target1 = resolvedRfbTarget("closeall-fail-1", 5901, Toggle.ON);
        ResolvedTarget target2 = resolvedRfbTarget("closeall-fail-2", 5902, Toggle.ON);
        TargetSource targetSource = id -> {
            if (id.equals(target1.target().id())) {
                return new TargetLookup.Found(target1);
            }
            if (id.equals(target2.target().id())) {
                return new TargetLookup.Found(target2);
            }
            return new TargetLookup.NotRegistered(id);
        };
        DesktopLeaseService leaseService = new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock);
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, clock);
        AtomicInteger fwdReleases = new AtomicInteger();
        RemoteForwarder forwarder = (req, ctrl) -> {
            ctrl.guard().beforeDispatch();
            return new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 46000 + req.port() % 10; }
                @Override public CleanupState release() {
                    fwdReleases.incrementAndGet();
                    return CleanupState.COMPLETE;
                }
            });
        };
        CountDownLatch leaderEnteredRelease = new CountDownLatch(1);
        CountDownLatch allowLeaderFail = new CountDownLatch(1);
        AtomicInteger clientCloses = new AtomicInteger();
        RfbClientFactory factory = createLeaderFailRfbFactory(leaderEnteredRelease, allowLeaderFail, clientCloses);
        DesktopRuntimeSettings settings = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 4, 2, 4_194_304, true, tmpDir
        );
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, factory,
            registry, new X11PreflightCheck(tmpDir, classifier),
            classifier, digester, clock, settings
        );
        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, target1.target().id(), target1.revision(), new RequestKey("op-closeall-fail-001"));
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, target2.target().id(), target2.revision(), new RequestKey("op-closeall-fail-002"));

        try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
            try {
                Future<List<TeardownReceipt>> leader = exec.submit(coordinator::closeAll);
                assertThat(leaderEnteredRelease.await(5, TimeUnit.SECONDS)).isTrue();
                AtomicReference<Thread> followerThread = new AtomicReference<>();
                Future<List<TeardownReceipt>> follower = exec.submit(() -> {
                    followerThread.set(Thread.currentThread());
                    return coordinator.closeAll();
                });
                awaitThreadState(followerThread, Thread.State.TIMED_WAITING);
                assertThat(follower.isDone()).isFalse();

                allowLeaderFail.countDown();
                assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class)
                    .hasRootCauseMessage("leader teardown fatal error");
                assertThatThrownBy(() -> follower.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class)
                    .hasRootCauseMessage("leader teardown fatal error");
            } finally {
                allowLeaderFail.countDown();
                exec.shutdownNow();
            }
        }
        assertThat(coordinator.activeSessionCount()).isZero();
        assertThat(clientCloses.get()).isEqualTo(2);
        assertThat(fwdReleases.get()).isEqualTo(2);
        assertThat(registry.activeForwardCount(s1.sessionId())).isZero();
        assertThat(registry.activeForwardCount(s2.sessionId())).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3565")
    @Test
    @DisplayName("closeAll wait timeout clamps large connectTimeout values without long overflow")
    void closeAllWaitTimeoutDoesNotOverflowOnLargeConnectTimeout(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        TargetSource targetSource = TargetLookup.NotRegistered::new;
        DesktopLeaseService leaseService = new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock);
        X11PreflightCheck preflight = new X11PreflightCheck(tmpDir, classifier);

        DesktopRuntimeSettings nearOverflow = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofMillis(Long.MAX_VALUE / 2 + 10L),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
        DesktopRuntimeSettings extremeOverflow = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(Long.MAX_VALUE),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
        DesktopRuntimeSettings smallConnect = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(1),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
        DesktopRuntimeSettings midConnect = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(20),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );

        DesktopSessionCoordinator c1 = new DesktopSessionCoordinator(
            leaseService, targetSource, simpleForwarder(45001), (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), preflight, classifier, digester, clock, nearOverflow
        );
        DesktopSessionCoordinator c2 = new DesktopSessionCoordinator(
            leaseService, targetSource, simpleForwarder(45001), (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), preflight, classifier, digester, clock, extremeOverflow
        );
        DesktopSessionCoordinator c3 = new DesktopSessionCoordinator(
            leaseService, targetSource, simpleForwarder(45001), (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), preflight, classifier, digester, clock, smallConnect
        );
        DesktopSessionCoordinator c4 = new DesktopSessionCoordinator(
            leaseService, targetSource, simpleForwarder(45001), (_, _, _, _) -> new FakeRfbClient(classifier),
            new OwnedForwardRegistry(classifier, clock), preflight, classifier, digester, clock, midConnect
        );

        assertThat(c1.closeAllWaitTimeoutNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(120_000L));
        assertThat(c2.closeAllWaitTimeoutNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(120_000L));
        assertThat(c3.closeAllWaitTimeoutNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(30_000L));
        assertThat(c4.closeAllWaitTimeoutNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(40_000L));
    }

    private RfbClientFactory createLeaderFailRfbFactory(
        CountDownLatch leaderEnteredRelease,
        CountDownLatch allowLeaderFail,
        AtomicInteger clientCloses
    ) {
        AtomicInteger createdClients = new AtomicInteger();
        return (_, _, _, _) -> {
            boolean failThisClient = createdClients.incrementAndGet() == 1;
            FakeRfbClient delegate = new FakeRfbClient(classifier);
            return new RfbClientPort() {
                @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                @Override public boolean isClosed() { return delegate.isClosed(); }
                @Override public boolean releaseHeldInputs() {
                    if (failThisClient) {
                        leaderEnteredRelease.countDown();
                        awaitLatch(allowLeaderFail);
                        throw new AssertionError("leader teardown fatal error");
                    }
                    return delegate.releaseHeldInputs();
                }
                @Override public void close() {
                    clientCloses.incrementAndGet();
                    delegate.close();
                }
            };
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4378")
    @Test
    @DisplayName("sendInput and observe persist CLOSED lease and preserve primary exception with suppressed dispose failure when client or teardown throws")
    void sendInputAndObservePersistClosedAndSuppressSecondaryDisposeFailure(@TempDir Path tmpDir) {
        MutableClock clock = new MutableClock();
        InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        DesktopLeaseService leaseService = new DesktopLeaseService(leaseStore, digester, clock);
        ResolvedTarget rfb = resolvedRfbTarget("linux-rfb-err", 5900, Toggle.ON);
        AtomicReference<Throwable> sendFailure = new AtomicReference<>();
        AtomicReference<Throwable> observeFailure = new AtomicReference<>();
        AtomicReference<Throwable> releaseFailure = new AtomicReference<>();
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            leaseService,
            _ -> new TargetLookup.Found(rfb),
            simpleForwarder(45988),
            (_, _, _, _) -> {
                FakeRfbClient delegate = new FakeRfbClient(classifier);
                return new RfbClientPort() {
                    @Override
                    public DesktopFrame observe(Duration timeout) {
                        Throwable err = observeFailure.getAndSet(null);
                        if (err instanceof Error e) {
                            throw e;
                        }
                        if (err instanceof RuntimeException r) {
                            throw r;
                        }
                        return delegate.observe(timeout);
                    }

                    @Override
                    public void sendInput(DesktopActions actions) {
                        Throwable err = sendFailure.getAndSet(null);
                        if (err instanceof Error e) {
                            throw e;
                        }
                        if (err instanceof RuntimeException r) {
                            throw r;
                        }
                        delegate.sendInput(actions);
                    }

                    @Override
                    public boolean releaseHeldInputs() {
                        Throwable err = releaseFailure.getAndSet(null);
                        if (err instanceof Error e) {
                            throw e;
                        }
                        if (err instanceof RuntimeException r) {
                            throw r;
                        }
                        return delegate.releaseHeldInputs();
                    }

                    @Override
                    public DesktopReadiness readState(Instant observedAt) {
                        return delegate.readState(observedAt);
                    }

                    @Override
                    public boolean isClosed() {
                        return delegate.isClosed();
                    }

                    @Override
                    public void close() {
                        Throwable err = closeFailure.getAndSet(null);
                        if (err instanceof Error e) {
                            throw e;
                        }
                        if (err instanceof RuntimeException r) {
                            throw r;
                        }
                        delegate.close();
                    }
                };
            },
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );

        // 1. sendInput throws AssertionError AND disposeLocked close() throws AssertionError ->
        //    primary AssertionError propagates with suppressed secondary failure and persistent lease is CLOSED.
        DesktopSessionSnapshot s1 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-send-err-close-01"));
        ObserveResult o1 = coordinator.observe(OWNER_1, s1.sessionId(), s1.epoch());
        sendFailure.set(new AssertionError("primary send error"));
        closeFailure.set(new AssertionError("secondary dispose failure"));
        assertThatThrownBy(() -> coordinator.input(OWNER_1, s1.sessionId(), s1.epoch(), o1.frameId(), 1L, 1L, "k-err-1",
            new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
            .isInstanceOf(AssertionError.class)
            .hasMessage("primary send error")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0])
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("secondary dispose failure");
            });
        assertThat(coordinator.activeSessionCount()).isZero();
        assertThat(leaseStore.findBySessionId(s1.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 2. observe throws AssertionError AND disposeLocked close throws AssertionError ->
        //    primary AssertionError propagates with suppressed secondary failure, session disposed, lease CLOSED.
        DesktopSessionSnapshot s2 = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-err-close-002"));
        observeFailure.set(new AssertionError("primary observe error"));
        closeFailure.set(new AssertionError("secondary observe dispose failure"));
        assertThatThrownBy(() -> coordinator.observe(OWNER_1, s2.sessionId(), s2.epoch()))
            .isInstanceOf(AssertionError.class)
            .hasMessage("primary observe error")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0])
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("secondary observe dispose failure");
            });
        assertThat(coordinator.activeSessionCount()).isZero();
        assertThat(leaseStore.findBySessionId(s2.sessionId()))
            .hasValueSatisfying(rec -> assertThat(rec.state()).isEqualTo(DesktopLeaseState.CLOSED));

        // 3. observe throws DESKTOP_TRANSPORT_CLOSED while live -> disposes session, forward, client, lease CLOSED, and allows immediate reopen.
        TargetSource rfbTargetSource = _ -> new TargetLookup.Found(rfb);
        AtomicInteger transportClosedFwdReleases = new AtomicInteger();
        AtomicBoolean transportClosedClientClosed = new AtomicBoolean();
        OwnedForwardRegistry tcRegistry = new OwnedForwardRegistry(classifier, clock);
        InMemoryLeaseStore tcStore = new InMemoryLeaseStore();
        DesktopSessionCoordinator tcCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(tcStore, digester, clock),
            rfbTargetSource,
            (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 43220; }
                @Override public CleanupState release() { transportClosedFwdReleases.incrementAndGet(); return CleanupState.COMPLETE; }
            }),
            (_, _, _, _) -> {
                FakeRfbClient delegate = new FakeRfbClient(classifier);
                return new RfbClientPort() {
                    @Override public DesktopFrame observe(Duration timeout) {
                        throw new DesktopFailureException(classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, ""));
                    }
                    @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                    @Override public boolean releaseHeldInputs() { return delegate.releaseHeldInputs(); }
                    @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                    @Override public boolean isClosed() { return delegate.isClosed(); }
                    @Override public void close() {
                        transportClosedClientClosed.set(true);
                        delegate.close();
                    }
                };
            },
            tcRegistry,
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        DesktopSessionSnapshot s3 = tcCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-tc-dispose-03"));
        assertDesktopError(() -> tcCoord.observe(OWNER_1, s3.sessionId(), s3.epoch()), DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED);
        assertThat(tcCoord.activeSessionCount()).isZero();
        assertThat(tcRegistry.activeForwardCount(s3.sessionId())).isZero();
        assertThat(transportClosedFwdReleases.get()).isEqualTo(1);
        assertThat(transportClosedClientClosed.get()).isTrue();
        assertThat(tcStore.countOpen()).isZero();
        DesktopSessionSnapshot reopened = tcCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-tc-reopen-004"));
        assertThat(tcCoord.activeSessionCount()).isEqualTo(1);
        tcCoord.close(OWNER_1, reopened.sessionId(), reopened.epoch());

        // 4. All sibling disposeLocked paths (observe DFE, close, reapExpiredSessions 2-session, status->ensureActive, open->cleanupFailedOpen)
        //    never leak OPEN leases, preserve primary exceptions via addSuppressed, and finish reaping remaining sessions.
        // 4a. observe DFE + secondary Error in disposeLocked
        DesktopSessionSnapshot s4a = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-obs-dfe-err-0004a"));
        observeFailure.set(new DesktopFailureException(classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, "")));
        closeFailure.set(new AssertionError("secondary dfe dispose failure"));
        assertThatThrownBy(() -> coordinator.observe(OWNER_1, s4a.sessionId(), s4a.epoch()))
            .isInstanceOfSatisfying(DesktopFailureException.class, dfe -> {
                assertThat(dfe.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
                assertThat(dfe.getSuppressed()).hasSize(1);
                assertThat(dfe.getSuppressed()[0]).isInstanceOf(AssertionError.class).hasMessage("secondary dfe dispose failure");
            });
        assertThat(leaseStore.countOpen()).isZero();

        // 4b. close + secondary Error in disposeLocked -> lease still CLOSED
        DesktopSessionSnapshot s4b = coordinator.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-close-err-000004b"));
        closeFailure.set(new AssertionError("secondary close failure"));
        assertThatThrownBy(() -> coordinator.close(OWNER_1, s4b.sessionId(), s4b.epoch()))
            .isInstanceOf(AssertionError.class).hasMessage("secondary close failure");
        assertThat(leaseStore.countOpen()).isZero();

        // 4c. reapExpiredSessions with 2 expired sessions where 1st throws Error -> 2nd still reaped & both leases EXPIRED
        ResolvedTarget rfb2 = resolvedRfbTarget("desktop-rfb-reap-2", 5900, Toggle.ON);
        TargetSource twoTargets = id -> id.equals(rfb.target().id()) ? new TargetLookup.Found(rfb) : new TargetLookup.Found(rfb2);
        MutableClock reapClock = new MutableClock();
        InMemoryLeaseStore reapStore = new InMemoryLeaseStore();
        AtomicInteger reapCloseIdx = new AtomicInteger();
        DesktopSessionCoordinator reapCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(reapStore, digester, reapClock),
            twoTargets,
            simpleForwarder(43221),
            (_, _, _, _) -> {
                FakeRfbClient delegate = new FakeRfbClient(classifier);
                return new RfbClientPort() {
                    @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                    @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                    @Override public boolean releaseHeldInputs() { return delegate.releaseHeldInputs(); }
                    @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                    @Override public boolean isClosed() { return delegate.isClosed(); }
                    @Override public void close() {
                        if (reapCloseIdx.incrementAndGet() == 1) {
                            throw new AssertionError("reap first close boom");
                        }
                        delegate.close();
                    }
                };
            },
            new OwnedForwardRegistry(classifier, reapClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            reapClock,
            testSettings(tmpDir)
        );
        reapCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-reap-err-sess-001"));
        reapCoord.open(OWNER_2, rfb2.target().id(), rfb2.revision(), new RequestKey("op-reap-err-sess-002"));
        reapClock.advance(Duration.ofHours(1));
        assertThatThrownBy(reapCoord::reapExpiredSessions)
            .isInstanceOf(AssertionError.class).hasMessage("reap first close boom");
        assertThat(reapCoord.activeSessionCount()).isZero();
        assertThat(reapStore.countOpen()).isZero();

        // 4d. status -> ensureActive expired + secondary Error in disposeLocked -> lease still EXPIRED
        MutableClock statusClock = new MutableClock();
        InMemoryLeaseStore statusStore = new InMemoryLeaseStore();
        DesktopSessionCoordinator statusCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(statusStore, digester, statusClock),
            rfbTargetSource,
            simpleForwarder(43222),
            (_, _, _, _) -> {
                FakeRfbClient delegate = new FakeRfbClient(classifier);
                return new RfbClientPort() {
                    @Override public DesktopFrame observe(Duration timeout) { return delegate.observe(timeout); }
                    @Override public void sendInput(DesktopActions actions) { delegate.sendInput(actions); }
                    @Override public boolean releaseHeldInputs() { return delegate.releaseHeldInputs(); }
                    @Override public DesktopReadiness readState(Instant observedAt) { return delegate.readState(observedAt); }
                    @Override public boolean isClosed() { return delegate.isClosed(); }
                    @Override public void close() {
                        throw new AssertionError("status ensureActive close boom");
                    }
                };
            },
            new OwnedForwardRegistry(classifier, statusClock),
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            statusClock,
            testSettings(tmpDir)
        );
        DesktopSessionSnapshot s4d = statusCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-status-err-00004d"));
        statusClock.advance(Duration.ofHours(1));
        assertThatThrownBy(() -> statusCoord.status(OWNER_1, s4d.sessionId(), s4d.epoch()))
            .isInstanceOf(AssertionError.class).hasMessage("status ensureActive close boom");
        assertThat(statusStore.countOpen()).isZero();

        // 4e. open -> cleanupFailedOpen with secondary Error -> primary open failure preserved with suppressed error & lease CLOSED
        InMemoryLeaseStore openErrStore = new InMemoryLeaseStore();
        OwnedForwardRegistry openErrRegistry = new OwnedForwardRegistry(classifier, clock);
        DesktopSessionCoordinator openErrCoord = new DesktopSessionCoordinator(
            new DesktopLeaseService(openErrStore, digester, clock),
            rfbTargetSource,
            (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override public int localPort() { return 43223; }
                @Override public CleanupState release() { throw new AssertionError("secondary open cleanup boom"); }
            }),
            (_, _, _, _) -> { throw new IllegalStateException("primary open failure"); },
            openErrRegistry,
            new X11PreflightCheck(tmpDir, classifier),
            classifier,
            digester,
            clock,
            testSettings(tmpDir)
        );
        assertThatThrownBy(() -> openErrCoord.open(OWNER_1, rfb.target().id(), rfb.revision(), new RequestKey("op-open-clean-err-4e")))
            .isInstanceOfSatisfying(IllegalStateException.class, ex -> {
                assertThat(ex).hasMessage("primary open failure");
                assertThat(ex.getSuppressed()).anySatisfy(sup ->
                    assertThat(sup).isInstanceOf(AssertionError.class).hasMessage("secondary open cleanup boom"));
            });
        assertThat(openErrCoord.activeSessionCount()).isZero();
        assertThat(openErrStore.countOpen()).isZero();
    }
}
