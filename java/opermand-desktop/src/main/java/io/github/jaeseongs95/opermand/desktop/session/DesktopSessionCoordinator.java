package io.github.jaeseongs95.opermand.desktop.session;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailure;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopBinding;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Coordinates persistent desktop leases ({@link DesktopLeaseService}), X11 preflight checks,
 * SSH local-forward ownership ({@link OwnedForwardRegistry}), and RFB frame/input sessions
 * ({@link RfbClientPort}).
 */
public final class DesktopSessionCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(DesktopSessionCoordinator.class);
    private static final String LOOPBACK_HOST = "127.0.0.1";
    private static final int MAX_AUTH_CREDENTIAL_LENGTH = 2048;
    private static final Pattern INPUT_REQUEST_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    private final DesktopLeaseService leaseService;
    private final TargetSource targetSource;
    private final RemoteForwarder forwarder;
    private final RfbClientFactory rfbClientFactory;
    private final OwnedForwardRegistry forwardRegistry;
    private final X11PreflightCheck x11PreflightCheck;
    private final DesktopFailureClassifier classifier;
    private final Digester digester;
    private final Clock clock;
    private final DesktopRuntimeSettings settings;
    private final ManagedXvncEndpointResolver xvncEndpointResolver;

    private final Object admissionLock = new Object();
    private final Map<String, LiveSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> activeResources = new ConcurrentHashMap<>();
    private volatile boolean shuttingDown;

    /** Resolved managed Xvnc endpoint metadata used for authenticated connection and deterministic remote cleanup. */
    public record ManagedXvncEndpoint(
        int rfbPort,
        int displayNumber,
        long pid,
        SecretValue vncPassword,
        String authDir
    ) {
        public ManagedXvncEndpoint {
            authDir = authDir == null ? "" : authDir;
        }

        public ManagedXvncEndpoint(int rfbPort) {
            this(rfbPort, -1, -1L, null, "");
        }
    }

    /** Optional resolver providing and cleaning up the target loopback RFB endpoint for managed Xvnc sessions. */
    @FunctionalInterface
    public interface ManagedXvncEndpointResolver {
        default boolean performsRemoteX11Preflight() {
            return false;
        }

        int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel);

        default ManagedXvncEndpoint resolveEndpoint(Target target, String sessionId, CancelSource cancel) {
            return new ManagedXvncEndpoint(resolveLoopbackRfbPort(target, sessionId, cancel));
        }

        default ManagedXvncEndpoint resolveEndpoint(
            Target target,
            TargetRevision expectedRevision,
            String sessionId,
            CancelSource cancel
        ) {
            return resolveEndpoint(target, sessionId, cancel);
        }

        default void releaseEndpoint(Target target, ManagedXvncEndpoint endpoint) {
            // Default no-op for test doubles implementing only resolveLoopbackRfbPort.
        }

        default void releaseEndpoint(Target target, TargetRevision targetRevision, ManagedXvncEndpoint endpoint) {
            releaseEndpoint(target, endpoint);
        }
    }

    /** Atomic pairing of an input dispatch receipt with the updated session snapshot. */
    public record InputOutcome(InputReceipt receipt, DesktopSessionSnapshot session) {
    }

    private enum SessionLifecycle {
        OPENING,
        READY,
        CLOSED
    }

    private static final class LiveSession {
        private final String sessionId;
        private final String ownerId;
        private final Target target;
        private final TargetId targetId;
        private final TargetRevision targetRevision;
        private final DesktopLeaseBackend backend;
        private final long epoch;
        private final String resourceKey;
        private final Instant expiresAt;
        private final CancelSource cancelSource;
        private final Object ioLock = new Object();

        private ManagedXvncEndpoint managedEndpoint;
        private RfbClientPort client;
        private volatile Instant idleExpiresAt;
        private DesktopReadiness readiness;
        private long frameSequence;
        private String lastFrameId;
        private int lastWidth;
        private int lastHeight;
        private long lastGeometryRevision;
        private long inputSequence;
        private String lastInputRequestKey;
        private Digest lastInputDigest;
        private InputReceipt lastInputReceipt;
        private boolean closed;
        private volatile boolean expired;
        private SessionLifecycle lifecycle = SessionLifecycle.OPENING;
        private final java.util.concurrent.CompletableFuture<Void> readyFuture = new java.util.concurrent.CompletableFuture<>();
        private int activeObserveCount;
        private TeardownReceipt teardownReceipt;

        private LiveSession(
            String sessionId,
            String ownerId,
            Target target,
            TargetId targetId,
            TargetRevision targetRevision,
            DesktopLeaseBackend backend,
            long epoch,
            String resourceKey,
            Instant expiresAt,
            Instant idleExpiresAt,
            CancelSource cancelSource,
            DesktopReadiness readiness
        ) {
            this.sessionId = sessionId;
            this.ownerId = ownerId;
            this.target = target;
            this.targetId = targetId;
            this.targetRevision = targetRevision;
            this.backend = backend;
            this.epoch = epoch;
            this.resourceKey = resourceKey;
            this.expiresAt = expiresAt;
            this.idleExpiresAt = idleExpiresAt;
            this.cancelSource = cancelSource;
            this.readiness = readiness;
        }
    }

    public DesktopSessionCoordinator(
        DesktopLeaseService leaseService,
        TargetSource targetSource,
        RemoteForwarder forwarder,
        RfbClientFactory rfbClientFactory,
        OwnedForwardRegistry forwardRegistry,
        X11PreflightCheck x11PreflightCheck,
        DesktopFailureClassifier classifier,
        Digester digester,
        Clock clock,
        DesktopRuntimeSettings settings
    ) {
        this(
            leaseService,
            targetSource,
            forwarder,
            rfbClientFactory,
            forwardRegistry,
            x11PreflightCheck,
            classifier,
            digester,
            clock,
            settings,
            (target, sessionId, cancel) -> {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
        );
    }

    public DesktopSessionCoordinator(
        DesktopLeaseService leaseService,
        TargetSource targetSource,
        RemoteForwarder forwarder,
        RfbClientFactory rfbClientFactory,
        OwnedForwardRegistry forwardRegistry,
        X11PreflightCheck x11PreflightCheck,
        DesktopFailureClassifier classifier,
        Digester digester,
        Clock clock,
        DesktopRuntimeSettings settings,
        ManagedXvncEndpointResolver xvncEndpointResolver
    ) {
        this.leaseService = Objects.requireNonNull(leaseService, "leaseService");
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.forwarder = Objects.requireNonNull(forwarder, "forwarder");
        this.rfbClientFactory = Objects.requireNonNull(rfbClientFactory, "rfbClientFactory");
        this.forwardRegistry = Objects.requireNonNull(forwardRegistry, "forwardRegistry");
        this.x11PreflightCheck = Objects.requireNonNull(x11PreflightCheck, "x11PreflightCheck");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.xvncEndpointResolver = Objects.requireNonNull(xvncEndpointResolver, "xvncEndpointResolver");
    }

    /** Opens a GUI desktop session or recovers the existing open session for {@code operationKey}. */
    public DesktopSessionSnapshot open(
        String ownerId,
        TargetId targetId,
        TargetRevision expectedRevision,
        RequestKey operationKey
    ) {
        validateOwnerId(ownerId);
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(expectedRevision, "expectedRevision");
        Objects.requireNonNull(operationKey, "operationKey");

        if (shuttingDown) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        reapExpiredSessions();

        ResolvedTarget resolved = requireTargetAt(targetId, expectedRevision);
        Target target = resolved.target();
        DesktopLeaseBackend backend = resolveBackend(target);
        if (backend == DesktopLeaseBackend.XVNC && !xvncEndpointResolver.performsRemoteX11Preflight()) {
            x11PreflightCheck.verify();
        } else if (backend == DesktopLeaseBackend.RDP) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }

        DesktopLeaseRecord lease = openPersistentLease(operationKey, new OwnerId(ownerId), targetId, expectedRevision, backend);
        LiveSession existing = sessions.get(lease.sessionId());
        if (existing != null) {
            return recoverExistingSession(existing, ownerId);
        }

        String resourceKey = computeResourceKey(target, lease.sessionId(), backend);
        Instant now = clock.instant();
        if (!lease.expiresAt().isAfter(now)) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        Instant idleDeadline = minInstant(lease.expiresAt(), now.plus(settings.idleTtl()));
        CancelSource cancelSource = new CancelSource();
        LiveSession fresh = new LiveSession(
            lease.sessionId(),
            ownerId,
            target,
            targetId,
            expectedRevision,
            backend,
            lease.epoch(),
            resourceKey,
            lease.expiresAt(),
            idleDeadline,
            cancelSource,
            DesktopReadiness.transportReady(now)
        );

        reserveLiveSlot(fresh);
        boolean completed = false;
        Throwable openFailure = null;
        try {
            ManagedXvncEndpoint endpoint = resolveEndpoint(target, expectedRevision, lease.sessionId(), cancelSource);
            fresh.managedEndpoint = endpoint;
            int remotePort = endpoint.rfbPort();
            ExecutionLimits forwardLimits = new ExecutionLimits(
                settings.connectTimeout(),
                settings.stopGrace(),
                ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM
            );
            RemoteTarget remoteTarget = new RemoteTarget(targetId, expectedRevision, target.writeProfile(), AccessMode.READ_WRITE);
            ForwardRequest forwardRequest = new ForwardRequest(remoteTarget, LOOPBACK_HOST, remotePort, forwardLimits);
            ExecutionControl control = new ExecutionControl(cancelSource, () -> verifyTargetBeforeDispatch(targetId, expectedRevision));

            ForwardHandle forward = forwardRegistry.openAndTrack(
                lease.sessionId(),
                forwarder,
                forwardRequest,
                control,
                lease.expiresAt()
            );

            RfbSessionOptions rfbOptions = new RfbSessionOptions(
                endpoint.vncPassword() == null && settings.allowAttachedRfbNoneSecurity(),
                settings.maxPixels(),
                settings.connectTimeout(),
                settings.observeTimeout(),
                endpoint.vncPassword()
            );
            RfbClientPort client = rfbClientFactory.open(LOOPBACK_HOST, forward.localPort(), rfbOptions, cancelSource);
            synchronized (fresh.ioLock) {
                if (fresh.closed) {
                    closeQuietly(client);
                    throw new DesktopFailureException(classifier.leaseExpired());
                }
                fresh.client = client;
                fresh.readiness = client.readState(clock.instant());
                fresh.idleExpiresAt = minInstant(fresh.expiresAt, clock.instant().plus(settings.idleTtl()));
                fresh.lifecycle = SessionLifecycle.READY;
            }
            fresh.readyFuture.complete(null);
            completed = true;
            return snapshotOf(fresh);
        } catch (DesktopFailureException ex) {
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_START_TIMEOUT && !lease.expiresAt().isAfter(clock.instant())) {
                DesktopFailureException expiredEx = new DesktopFailureException(classifier.leaseExpired(), ex);
                openFailure = expiredEx;
                throw expiredEx;
            }
            openFailure = ex;
            throw ex;
        } catch (DispatchRefusedException ex) {
            DesktopFailureException staleEx = new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_TARGET, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
            openFailure = staleEx;
            throw staleEx;
        } catch (RuntimeException | Error ex) {
            openFailure = ex;
            throw ex;
        } finally {
            if (!completed) {
                cleanupFailedOpen(fresh, openFailure);
            }
        }
    }

    /** Reads the current status of an open session, verifying owner, epoch, target, and expiration. */
    public DesktopSessionSnapshot status(String ownerId, String sessionId, long epoch) {
        LiveSession session = requireLiveSession(ownerId, sessionId, epoch);
        boolean expiredToPersist = false;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                requireTargetAt(session.targetId, session.targetRevision);
                Instant now = clock.instant();
                session.readiness = session.client.readState(now);
                session.idleExpiresAt = minInstant(session.expiresAt, now.plus(settings.idleTtl()));
                return snapshotOf(session);
            }
        } catch (DesktopFailureException ex) {
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                expiredToPersist = true;
            }
            throw ex;
        } finally {
            if (expiredToPersist) {
                expirePersistentLeaseQuietly(session.sessionId);
            }
        }
    }

    /** Captures a PNG framebuffer observation and updates the active frame/geometry metadata. */
    public ObserveResult observe(String ownerId, String sessionId, long epoch) {
        LiveSession session = requireLiveSession(ownerId, sessionId, epoch);
        RfbClientPort activeClient;
        boolean enteredObserve = false;
        boolean persistExpired = false;
        boolean persistClosed = false;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                requireTargetAt(session.targetId, session.targetRevision);
                activeClient = session.client;
                session.activeObserveCount++;
                enteredObserve = true;
            }
            DesktopFrame frame = activeClient.observe(settings.observeTimeout());
            synchronized (session.ioLock) {
                session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                enteredObserve = false;
                if (session.expired || !session.expiresAt.isAfter(clock.instant())) {
                    disposeLocked(session, false, true);
                    persistExpired = true;
                    throw new DesktopFailureException(classifier.leaseExpired());
                }
                ensureActive(session);
                Instant now = clock.instant();
                session.frameSequence++;
                session.lastFrameId = session.sessionId + ":" + session.frameSequence;
                session.lastWidth = frame.width();
                session.lastHeight = frame.height();
                session.lastGeometryRevision = frame.geometryRevision();
                session.readiness = session.client.readState(now);
                session.idleExpiresAt = minInstant(session.expiresAt, now.plus(settings.idleTtl()));
                return new ObserveResult(
                    snapshotOf(session),
                    session.lastFrameId,
                    frame.width(),
                    frame.height(),
                    frame.geometryRevision(),
                    frame.pngBytes()
                );
            }
        } catch (DesktopFailureException ex) {
            synchronized (session.ioLock) {
                if (enteredObserve) {
                    session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                    enteredObserve = false;
                }
                if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED || session.expired) {
                    disposeLocked(session, false, true);
                    persistExpired = true;
                    throw new DesktopFailureException(classifier.leaseExpired(), ex);
                }
                if (!session.expiresAt.isAfter(clock.instant())
                    || (!session.closed && !session.idleExpiresAt.isAfter(clock.instant()))) {
                    disposeLocked(session, false, true);
                    persistExpired = true;
                    throw new DesktopFailureException(classifier.leaseExpired(), ex);
                }
                if (ex.errorCode() != DesktopErrorCode.DESKTOP_TIMEOUT && !session.closed) {
                    disposeLocked(session, false, false);
                    persistClosed = true;
                }
            }
            throw ex;
        } finally {
            if (enteredObserve) {
                synchronized (session.ioLock) {
                    session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                }
            }
            if (persistExpired) {
                expirePersistentLeaseQuietly(session.sessionId);
            } else if (persistClosed) {
                closePersistentLeaseQuietly(session.sessionId, session.epoch);
            }
        }
    }

    /** Dispatches validated GUI input actions and returns the receipt and updated snapshot atomically. */
    public InputOutcome inputWithSnapshot(
        String ownerId,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions
    ) {
        return dispatchInput(ownerId, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions, false);
    }

    /** Dispatches validated GUI input actions against the most recently observed frame and geometry. */
    public InputReceipt input(
        String ownerId,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions
    ) {
        return inputWithSnapshot(ownerId, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions).receipt();
    }

    /**
     * Dispatches owner-only authentication actions ({@code sas} or one-time {@code credential}), returning both
     * the input receipt and updated session snapshot while zeroing the secret buffer immediately.
     */
    public InputOutcome authenticateWithSnapshot(
        String ownerId,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        String authAction,
        boolean confirmed,
        char[] secretValue
    ) {
        try {
            if (!confirmed) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            DesktopActions actions;
            if ("sas".equals(authAction)) {
                if (secretValue != null) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                actions = new DesktopActions(List.of(
                    new DesktopAction.KeyAction(0xffe3, true),
                    new DesktopAction.KeyAction(0xffe9, true),
                    new DesktopAction.KeyAction(0xffff, true),
                    new DesktopAction.KeyAction(0xffff, false),
                    new DesktopAction.KeyAction(0xffe9, false),
                    new DesktopAction.KeyAction(0xffe3, false)
                ));
            } else if ("credential".equals(authAction)) {
                actions = buildCredentialActions(secretValue);
            } else {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            return dispatchInput(ownerId, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions, true);
        } finally {
            if (secretValue != null) {
                Arrays.fill(secretValue, '\0');
            }
        }
    }

    /**
     * Dispatches owner-only authentication actions ({@code sas} or one-time {@code credential}) and zeroes
     * the caller's secret buffer immediately without storing a replayable receipt or digest.
     */
    public InputReceipt authenticate(
        String ownerId,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        String authAction,
        boolean confirmed,
        char[] secretValue
    ) {
        return authenticateWithSnapshot(
            ownerId, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, authAction, confirmed, secretValue
        ).receipt();
    }

    /**
     * Closes a desktop session, releases held inputs, closes and confirms teardown of all owned SSH local
     * forwards, transitions the persistent lease, and returns an explicit {@link CloseResult}.
     */
    public CloseResult close(String ownerId, String sessionId, long epoch) {
        validateOwnerId(ownerId);
        Objects.requireNonNull(sessionId, "sessionId");
        LiveSession session = sessions.get(sessionId);
        if (session == null) {
            return closeAbsentOrExpiredSession(ownerId, sessionId, epoch);
        }
        if (!session.ownerId.equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (session.epoch != epoch) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        boolean persistExpired = false;
        CloseResult result;
        synchronized (session.ioLock) {
            Instant now = clock.instant();
            if (!session.closed && (!session.expiresAt.isAfter(now) || !session.idleExpiresAt.isAfter(now))) {
                disposeLocked(session, false, true);
                persistExpired = true;
                result = null;
            } else {
                TeardownReceipt receipt = disposeLocked(session, true, false);
                DesktopSessionSnapshot snapshot = new DesktopSessionSnapshot(
                    session.sessionId,
                    session.epoch,
                    "closed",
                    session.targetId.value(),
                    session.targetRevision.hex(),
                    session.expiresAt.toEpochMilli(),
                    session.idleExpiresAt.toEpochMilli(),
                    session.backend,
                    session.readiness,
                    session.inputSequence + 1L,
                    session.lastInputReceipt
                );
                result = new CloseResult(snapshot, receipt);
            }
        }
        if (persistExpired) {
            expirePersistentLeaseQuietly(sessionId);
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        closePersistentLeaseQuietly(sessionId, epoch);
        return result;
    }

    /** Closes every live session belonging to {@code ownerId}. */
    public List<TeardownReceipt> closeOwner(String ownerId) {
        validateOwnerId(ownerId);
        List<LiveSession> matching = new ArrayList<>();
        for (LiveSession session : sessions.values()) {
            if (session.ownerId.equals(ownerId)) {
                matching.add(session);
            }
        }
        List<TeardownReceipt> receipts = new ArrayList<>(matching.size());
        for (LiveSession session : matching) {
            synchronized (session.ioLock) {
                receipts.add(disposeLocked(session, true, false));
            }
            closePersistentLeaseQuietly(session.sessionId, session.epoch);
        }
        return List.copyOf(receipts);
    }

    /** Closes all live sessions during portal shutdown. */
    public List<TeardownReceipt> closeAll() {
        shuttingDown = true;
        List<LiveSession> all = List.copyOf(sessions.values());
        List<TeardownReceipt> receipts = new ArrayList<>(all.size());
        for (LiveSession session : all) {
            synchronized (session.ioLock) {
                receipts.add(disposeLocked(session, true, false));
            }
            closePersistentLeaseQuietly(session.sessionId, session.epoch);
        }
        receipts.addAll(forwardRegistry.teardownAll());
        return List.copyOf(receipts);
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    private InputOutcome dispatchInput(
        String ownerId,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions,
        boolean privateInput
    ) {
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(actions, "actions");
        if (sequence < 1L || geometryRevision < 1L || frameId.isEmpty() || frameId.length() > 256
            || !INPUT_REQUEST_KEY_PATTERN.matcher(requestKey).matches()) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        LiveSession session = requireLiveSession(ownerId, sessionId, epoch);
        boolean persistExpired = false;
        boolean persistClosed = false;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                requireTargetAt(session.targetId, session.targetRevision);
                Digest requestDigest = privateInput ? null : digestInput(frameId, geometryRevision, actions);
                if (sequence == session.inputSequence) {
                    if (privateInput || session.lastInputDigest == null) {
                        throw new DesktopFailureException(
                            classifier.classify(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                        );
                    }
                    if (!requestKey.equals(session.lastInputRequestKey) || !requestDigest.equals(session.lastInputDigest)) {
                        throw new DesktopFailureException(
                            classifier.classify(DesktopErrorCode.DESKTOP_INPUT_CONFLICT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                        );
                    }
                    return new InputOutcome(session.lastInputReceipt, snapshotOf(session));
                }
                if (sequence != session.inputSequence + 1L) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                if (requestKey.equals(session.lastInputRequestKey)) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_INPUT_CONFLICT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                if (session.lastFrameId == null
                    || !frameId.equals(session.lastFrameId)
                    || geometryRevision != session.lastGeometryRevision) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_STALE_FRAME, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                try {
                    actions.validate(session.lastWidth, session.lastHeight);
                } catch (IllegalArgumentException ex) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                        ex
                    );
                }
                session.inputSequence = sequence;
                session.lastInputRequestKey = requestKey;
                InputReceipt receipt = new InputReceipt(session.sessionId, sequence, requestKey, "sent");
                session.lastInputDigest = requestDigest;
                session.lastInputReceipt = privateInput ? null : receipt;
                try {
                    session.client.sendInput(actions);
                } catch (RuntimeException ex) {
                    disposeLocked(session, false, false);
                    persistClosed = true;
                    throw ex;
                }
                session.idleExpiresAt = minInstant(session.expiresAt, clock.instant().plus(settings.idleTtl()));
                return new InputOutcome(receipt, snapshotOf(session));
            }
        } catch (DesktopFailureException ex) {
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                persistExpired = true;
            }
            throw ex;
        } finally {
            if (persistExpired) {
                expirePersistentLeaseQuietly(session.sessionId);
            } else if (persistClosed) {
                closePersistentLeaseQuietly(session.sessionId, session.epoch);
            }
        }
    }

    private DesktopActions buildCredentialActions(char[] secretValue) {
        if (secretValue == null || secretValue.length == 0 || secretValue.length > MAX_AUTH_CREDENTIAL_LENGTH) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        for (char ch : secretValue) {
            if (ch < 0x20 || ch == 0x7f) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
        }
        String text = new String(secretValue);
        if (!Utf8Text.isWellFormed(text)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        return new DesktopActions(List.of(new DesktopAction.TextAction(text)));
    }

    private DesktopSessionSnapshot recoverExistingSession(LiveSession existing, String ownerId) {
        if (!existing.ownerId.equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (!existing.readyFuture.isDone()) {
            try {
                existing.readyFuture.get(settings.connectTimeout().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new DesktopFailureException(classifier.startTimeout(), ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                    ex
                );
            } catch (java.util.concurrent.ExecutionException ex) {
                if (ex.getCause() instanceof DesktopFailureException failureEx) {
                    throw failureEx;
                }
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, ""),
                    ex.getCause()
                );
            }
        }
        boolean expiredToPersist = false;
        try {
            synchronized (existing.ioLock) {
                ensureActive(existing);
                return snapshotOf(existing);
            }
        } catch (DesktopFailureException ex) {
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                expiredToPersist = true;
            }
            throw ex;
        } finally {
            if (expiredToPersist) {
                expirePersistentLeaseQuietly(existing.sessionId);
            }
        }
    }

    /**
     * Reaps expired and idle-timed-out desktop sessions, releasing capacity and expiring leases outside {@code admissionLock}
     * to maintain the global {@code session.ioLock -> admissionLock} lock order.
     */
    public int reapExpiredSessions() {
        Instant now = clock.instant();
        List<LiveSession> candidates = new ArrayList<>();
        for (LiveSession session : sessions.values()) {
            if (!session.expiresAt.isAfter(now) || !session.idleExpiresAt.isAfter(now)) {
                candidates.add(session);
            }
        }
        int reaped = 0;
        for (LiveSession session : candidates) {
            boolean disposed = false;
            synchronized (session.ioLock) {
                if (session.closed || sessions.get(session.sessionId) != session) {
                    continue;
                }
                Instant checkNow = clock.instant();
                if (session.expiresAt.isAfter(checkNow)
                    && (session.activeObserveCount > 0 || session.idleExpiresAt.isAfter(checkNow))) {
                    continue;
                }
                disposeLocked(session, false, true);
                disposed = true;
            }
            if (disposed) {
                expirePersistentLeaseQuietly(session.sessionId);
                reaped++;
            }
        }
        return reaped;
    }

    private void reserveLiveSlot(LiveSession fresh) {
        reapExpiredSessions();
        synchronized (admissionLock) {
            if (shuttingDown) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            if (activeResources.containsKey(fresh.resourceKey)) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_RESOURCE_BUSY, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            long ownerCount = sessions.values().stream()
                .filter(s -> s.ownerId.equals(fresh.ownerId))
                .count();
            if (sessions.size() >= settings.maxSessions() || ownerCount >= settings.maxPerOwner()) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CAPACITY, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            sessions.put(fresh.sessionId, fresh);
            activeResources.put(fresh.resourceKey, fresh.sessionId);
        }
    }

    private void cleanupFailedOpen(LiveSession fresh, Throwable openFailure) {
        boolean expiredOpen = openFailure instanceof DesktopFailureException dfe
            && dfe.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED;
        if (openFailure != null && !fresh.readyFuture.isDone()) {
            fresh.readyFuture.completeExceptionally(openFailure);
        }
        synchronized (fresh.ioLock) {
            disposeLocked(fresh, false, expiredOpen);
        }
        if (expiredOpen) {
            expirePersistentLeaseQuietly(fresh.sessionId);
        } else {
            closePersistentLeaseQuietly(fresh.sessionId, fresh.epoch);
        }
    }

    private TeardownReceipt disposeLocked(LiveSession session, boolean attemptInputRelease, boolean expired) {
        if (session.teardownReceipt != null) {
            return session.teardownReceipt;
        }
        session.closed = true;
        if (expired) {
            session.expired = true;
        }
        session.lifecycle = SessionLifecycle.CLOSED;
        if (!session.readyFuture.isDone()) {
            session.readyFuture.completeExceptionally(new DesktopFailureException(
                expired
                    ? classifier.leaseExpired()
                    : classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            ));
        }
        session.cancelSource.cancel();
        boolean releaseSent = false;
        if (attemptInputRelease && session.client != null) {
            try {
                releaseSent = session.client.releaseHeldInputs();
            } catch (RuntimeException ex) {
                LOG.debug("Failed to release held desktop inputs during close of session {}", session.sessionId, ex);
            }
        }
        closeQuietly(session.client);
        TeardownReceipt receipt = forwardRegistry.teardownSession(session.sessionId, releaseSent);
        if (session.managedEndpoint != null && session.backend == DesktopLeaseBackend.XVNC) {
            try {
                xvncEndpointResolver.releaseEndpoint(session.target, session.targetRevision, session.managedEndpoint);
            } catch (RuntimeException ex) {
                LOG.warn("Failed to tear down managed Xvnc process for session {}", session.sessionId, ex);
            }
        }
        session.teardownReceipt = receipt;
        synchronized (admissionLock) {
            sessions.remove(session.sessionId, session);
            activeResources.remove(session.resourceKey, session.sessionId);
        }
        forwardRegistry.forgetSession(session.sessionId);
        return receipt;
    }

    private CloseResult closeAbsentOrExpiredSession(String ownerId, String sessionId, long epoch) {
        DesktopLeaseRecord record = leaseService.findBySessionId(sessionId)
            .orElseThrow(() -> new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            ));
        if (!record.owner().value().equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (record.epoch() != epoch) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (record.state() == DesktopLeaseState.EXPIRED) {
            TeardownReceipt receipt = forwardRegistry.teardownSession(sessionId, false);
            LOG.debug("Closed residual forwards for expired session {}: {}", sessionId, receipt.status());
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        TeardownReceipt receipt = forwardRegistry.teardownSession(sessionId, false);
        DesktopLeaseRecord closed = closePersistentLease(sessionId, epoch);
        return new CloseResult(
            new DesktopSessionSnapshot(
                closed.sessionId(),
                closed.epoch(),
                "closed",
                closed.targetId().value(),
                closed.targetRevision().hex(),
                closed.expiresAt().toEpochMilli(),
                closed.expiresAt().toEpochMilli(),
                closed.backend(),
                DesktopReadiness.transportReady(clock.instant()),
                1L,
                null
            ),
            receipt
        );
    }

    private LiveSession requireLiveSession(String ownerId, String sessionId, long epoch) {
        validateOwnerId(ownerId);
        Objects.requireNonNull(sessionId, "sessionId");
        LiveSession session = sessions.get(sessionId);
        if (session == null) {
            DesktopLeaseRecord record = leaseService.findBySessionId(sessionId).orElse(null);
            if (record == null || !record.owner().value().equals(ownerId)) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            if (record.epoch() != epoch) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            if (record.state() == DesktopLeaseState.EXPIRED) {
                throw new DesktopFailureException(classifier.leaseExpired());
            }
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (!session.ownerId.equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (session.epoch != epoch) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        return session;
    }

    private void ensureActive(LiveSession session) {
        if (session.expired) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        if (session.closed || session.lifecycle != SessionLifecycle.READY) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        Instant now = clock.instant();
        if (!session.expiresAt.isAfter(now) || !session.idleExpiresAt.isAfter(now)) {
            disposeLocked(session, false, true);
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        if (session.client == null || session.client.isClosed()) {
            disposeLocked(session, false, false);
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
    }

    private ResolvedTarget requireTargetAt(TargetId targetId, TargetRevision expectedRevision) {
        TargetLookup lookup = targetSource.lookup(targetId);
        return switch (lookup) {
            case TargetLookup.NotRegistered ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case TargetLookup.Disabled ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case TargetLookup.Found found -> {
                if (!found.target().revision().equals(expectedRevision)) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_STALE_TARGET, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield found.target();
            }
        };
    }

    private void verifyTargetBeforeDispatch(TargetId targetId, TargetRevision expectedRevision) {
        TargetLookup lookup = targetSource.lookup(targetId);
        if (!(lookup instanceof TargetLookup.Found found) || !found.target().revision().equals(expectedRevision)) {
            throw new DispatchRefusedException(
                DispatchFailure.refused(DispatchReason.TARGET_CHANGED, DispatchStage.TARGET_GUARD)
            );
        }
    }

    private DesktopLeaseBackend resolveBackend(Target target) {
        return switch (target.desktop()) {
            case DesktopSettings.NoDesktop ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case DesktopSettings.AttachedRfb rfb -> {
                if (!rfb.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.RFB;
            }
            case DesktopSettings.ManagedXvnc xvnc -> {
                if (!xvnc.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.XVNC;
            }
            case DesktopSettings.Rdp rdp -> {
                if (!rdp.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.RDP;
            }
        };
    }

    private ManagedXvncEndpoint resolveEndpoint(
        Target target,
        TargetRevision expectedRevision,
        String sessionId,
        CancelSource cancelSource
    ) {
        return switch (target.desktop()) {
            case DesktopSettings.AttachedRfb rfb -> new ManagedXvncEndpoint(rfb.port());
            case DesktopSettings.ManagedXvnc ignored ->
                xvncEndpointResolver.resolveEndpoint(target, expectedRevision, sessionId, cancelSource);
            case DesktopSettings.NoDesktop ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case DesktopSettings.Rdp ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        };
    }

    private void expirePersistentLeaseQuietly(String sessionId) {
        try {
            leaseService.expireIfOpen(sessionId);
        } catch (RuntimeException ex) {
            LOG.debug("Lease expire during cleanup for session {} yielded {}", sessionId, ex.getMessage());
        }
    }

    private DesktopLeaseRecord openPersistentLease(
        RequestKey operationKey,
        OwnerId owner,
        TargetId targetId,
        TargetRevision expectedRevision,
        DesktopLeaseBackend backend
    ) {
        try {
            return leaseService.open(operationKey, owner, targetId, expectedRevision, backend, settings.leaseTtl());
        } catch (RequestRefusedException ex) {
            throw mapLeaseRefusal(ex);
        }
    }

    private DesktopLeaseRecord closePersistentLease(String sessionId, long epoch) {
        try {
            return leaseService.close(sessionId, epoch);
        } catch (RequestRefusedException ex) {
            throw mapLeaseRefusal(ex);
        }
    }

    private void closePersistentLeaseQuietly(String sessionId, long epoch) {
        try {
            leaseService.close(sessionId, epoch);
        } catch (RuntimeException ex) {
            LOG.debug("Lease close during cleanup for session {} yielded {}", sessionId, ex.getMessage());
        }
    }

    private DesktopFailureException mapLeaseRefusal(RequestRefusedException ex) {
        ErrorCode code = ex.code();
        if (code == DesktopErrorCode.DESKTOP_EXPIRED) {
            return new DesktopFailureException(classifier.leaseExpired(), ex);
        }
        if (code instanceof DesktopErrorCode desktopCode) {
            return new DesktopFailureException(
                classifier.classify(desktopCode, ex.retryable(), ex.attempt(), ""),
                ex
            );
        }
        return new DesktopFailureException(
            new DesktopFailure(
                DesktopErrorCode.DESKTOP_OPEN_CONFLICT,
                code.name(),
                "The desktop operationKey conflicts with an earlier open request. (" + code.name() + ")",
                ex.retryable(),
                ex.attempt()
            ),
            ex
        );
    }

    private String computeResourceKey(Target target, String sessionId, DesktopLeaseBackend backend) {
        CanonicalForm form = new CanonicalForm()
            .field("targetId", target.id().value())
            .field("backend", backend.name());
        if (backend == DesktopLeaseBackend.XVNC) {
            form.field("sessionId", sessionId);
        } else if (target.desktop() instanceof DesktopSettings.AttachedRfb rfb) {
            form.field("port", rfb.port());
        }
        return form.digest(digester).hex();
    }

    private Digest digestInput(String frameId, long geometryRevision, DesktopActions actions) {
        CanonicalForm form = new CanonicalForm()
            .field("frameId", frameId)
            .field("geometryRevision", geometryRevision)
            .field("actionCount", actions.actions().size());
        int index = 0;
        for (DesktopAction action : actions.actions()) {
            String prefix = "a" + index + ".";
            switch (action) {
                case DesktopAction.KeyAction key -> form.field(prefix + "type", "key")
                    .field(prefix + "keysym", key.keysym())
                    .field(prefix + "down", key.down() ? 1 : 0);
                case DesktopAction.PointerAction ptr -> form.field(prefix + "type", "pointer")
                    .field(prefix + "x", ptr.x())
                    .field(prefix + "y", ptr.y())
                    .field(prefix + "buttons", ptr.buttons());
                case DesktopAction.TextAction text -> form.field(prefix + "type", "text")
                    .field(prefix + "len", text.text().getBytes(StandardCharsets.UTF_8).length)
                    .field(prefix + "text", text.text());
            }
            index++;
        }
        return form.digest(digester);
    }

    private DesktopSessionSnapshot snapshotOf(LiveSession session) {
        return new DesktopSessionSnapshot(
            session.sessionId,
            session.epoch,
            session.closed ? "closed" : "open",
            session.targetId.value(),
            session.targetRevision.hex(),
            session.expiresAt.toEpochMilli(),
            session.idleExpiresAt.toEpochMilli(),
            session.backend,
            session.readiness,
            session.inputSequence + 1L,
            session.lastInputReceipt
        );
    }

    private void validateOwnerId(String ownerId) {
        if (ownerId == null || ownerId.isEmpty() || ownerId.length() > DesktopBinding.MAX_OWNER_LENGTH) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_BINDING, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
    }

    private static Instant minInstant(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static void closeQuietly(RfbClientPort client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (RuntimeException ex) {
            LOG.debug("Failed to close RFB client during teardown", ex);
        }
    }
}
