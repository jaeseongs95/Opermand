package io.github.jaeseongs95.opermand.desktop.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.model.TeardownStatus;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopBinding;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Coordinates live desktop sessions by delegating persistent lease synchronization to
 * {@link DesktopLeaseSynchronizer}, target/endpoint/transport lifecycle to {@link DesktopEndpointLifecycle},
 * and input/authentication validation to {@link DesktopInputDispatcher}.
 */
public final class DesktopSessionCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(DesktopSessionCoordinator.class);
    static final int DEFAULT_MAX_RETIRED_SESSIONS = 4096;

    private final DesktopLeaseSynchronizer leaseSync;
    private final DesktopEndpointLifecycle endpointLifecycle;
    private final DesktopInputDispatcher inputDispatcher;
    private final OwnedForwardRegistry forwardRegistry;
    private final DesktopFailureClassifier classifier;
    private final Clock clock;
    private final DesktopRuntimeSettings settings;
    private final int maxRetiredSessions;

    private final ReentrantLock admissionLock = new ReentrantLock();
    private final Condition preReserveDrained = admissionLock.newCondition();
    private final Condition closeAllFinished = admissionLock.newCondition();
    private final Map<String, LiveDesktopSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> activeResources = new ConcurrentHashMap<>();
    private final Map<String, DesktopLeaseState> retiredSessions = new LinkedHashMap<>();
    private final ThreadLocal<Integer> preReserveDepth = new ThreadLocal<>();
    private int inFlightPreReserveOpens;
    private CloseAllAttempt activeCloseAll;
    private volatile boolean shuttingDown;

    private static final class CloseAllAttempt {
        final Thread owner;
        boolean finished;
        Throwable failure;

        CloseAllAttempt(Thread owner) {
            this.owner = owner;
        }
    }
    // Package-private test seam used to pause deterministically between the shuttingDown check and slot insertion.
    volatile Runnable beforeReservePutForTest;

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
            (_, _, _) -> {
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
            xvncEndpointResolver,
            DEFAULT_MAX_RETIRED_SESSIONS
        );
    }

    DesktopSessionCoordinator(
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
        ManagedXvncEndpointResolver xvncEndpointResolver,
        int maxRetiredSessions
    ) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.forwardRegistry = Objects.requireNonNull(forwardRegistry, "forwardRegistry");
        this.maxRetiredSessions = Math.max(1, maxRetiredSessions);
        this.leaseSync = new DesktopLeaseSynchronizer(leaseService, classifier, clock, settings);
        this.endpointLifecycle = new DesktopEndpointLifecycle(
            targetSource,
            forwarder,
            rfbClientFactory,
            forwardRegistry,
            x11PreflightCheck,
            classifier,
            digester,
            settings,
            xvncEndpointResolver
        );
        this.inputDispatcher = new DesktopInputDispatcher(classifier, digester);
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

        acquirePreReserveSlot();
        boolean preReserveActive = true;
        Target target;
        DesktopLeaseBackend backend;
        DesktopLeaseRecord lease;
        LiveDesktopSession fresh;
        CancelSource cancelSource = new CancelSource();
        try {
            reapExpiredSessions();

            ResolvedTarget resolved = endpointLifecycle.requireTargetAt(targetId, expectedRevision);
            target = resolved.target();
            backend = endpointLifecycle.resolveBackendAndPreflight(target);
            admissionLock.lock();
            try {
                if (shuttingDown) {
                    throw terminationFailure(false);
                }
            } finally {
                admissionLock.unlock();
            }

            lease = leaseSync.open(operationKey, new OwnerId(ownerId), targetId, expectedRevision, backend);
            LiveDesktopSession existing = sessions.get(lease.sessionId());
            if (existing != null) {
                releasePreReserveSlot();
                preReserveActive = false;
                return recoverExistingSession(existing, ownerId);
            }

            LiveDesktopSession joined;
            boolean expiredBeforeReserve = false;
            try {
                String resourceKey = endpointLifecycle.computeResourceKey(target, lease.sessionId(), backend);
                Instant now = clock.instant();
                if (!lease.expiresAt().isAfter(now)) {
                    expiredBeforeReserve = true;
                    throw new DesktopFailureException(classifier.leaseExpired());
                }
                Instant idleDeadline = minInstant(lease.expiresAt(), now.plus(settings.idleTtl()));
                fresh = new LiveDesktopSession(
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
                joined = reserveLiveSlotOrJoin(fresh);
            } catch (RuntimeException | Error ex) {
                cleanupUnreservedLease(lease, expiredBeforeReserve);
                throw ex;
            }
            if (joined != null) {
                releasePreReserveSlot();
                preReserveActive = false;
                return recoverExistingSession(joined, ownerId);
            }
            // Pre-reserve counter was decremented atomically with slot insertion under admissionLock.
            preReserveActive = false;
        } finally {
            if (preReserveActive) {
                releasePreReserveSlot();
            }
        }
        boolean completed = false;
        Throwable openFailure = null;
        try {
            synchronized (fresh.ioLock) {
                if (fresh.closed) {
                    throw terminationFailure(fresh.expired);
                }
            }
            leaseSync.verifyOpenLease(lease.sessionId(), lease.epoch());
            ManagedXvncEndpoint endpoint = endpointLifecycle.resolveEndpoint(
                target, expectedRevision, lease.sessionId(), cancelSource
            );
            boolean closedDuringResolve = false;
            boolean expiredDuringResolve = false;
            synchronized (fresh.ioLock) {
                if (fresh.closed) {
                    closedDuringResolve = true;
                    expiredDuringResolve = fresh.expired;
                } else {
                    fresh.managedEndpoint = endpoint;
                }
            }
            if (closedDuringResolve) {
                if (backend == DesktopLeaseBackend.XVNC) {
                    endpointLifecycle.releaseEndpointSync(target, expectedRevision, endpoint, fresh.sessionId);
                }
                throw terminationFailure(expiredDuringResolve);
            }

            synchronized (fresh.ioLock) {
                if (fresh.closed) {
                    throw terminationFailure(fresh.expired);
                }
            }
            RfbClientPort client = endpointLifecycle.openTransport(
                target, targetId, expectedRevision, lease.sessionId(), lease.expiresAt(), endpoint, cancelSource
            );
            synchronized (fresh.ioLock) {
                if (fresh.closed) {
                    closeQuietly(client);
                    throw terminationFailure(fresh.expired);
                }
                Instant nowAfterOpen = clock.instant();
                if (!fresh.expiresAt.isAfter(nowAfterOpen)) {
                    closeQuietly(client);
                    throw terminationFailure(true);
                }
                fresh.client = client;
                fresh.readiness = client.readState(nowAfterOpen);
                fresh.idleExpiresAt = minInstant(fresh.expiresAt, nowAfterOpen.plus(settings.idleTtl()));
                fresh.lifecycle = LiveDesktopSession.Lifecycle.READY;
            }
            fresh.readyFuture.complete(null);
            completed = true;
            return fresh.snapshot();
        } catch (DesktopFailureException ex) {
            if (ex.errorCode() != DesktopErrorCode.DESKTOP_EXPIRED
                && (fresh.expired
                    || (ex.errorCode() == DesktopErrorCode.DESKTOP_START_TIMEOUT && !lease.expiresAt().isAfter(clock.instant())))) {
                DesktopFailureException expiredEx = new DesktopFailureException(classifier.leaseExpired(), ex);
                openFailure = expiredEx;
                throw expiredEx;
            }
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_STALE_LEASE && fresh.closed) {
                DesktopFailureException closedEx = new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                    ex
                );
                openFailure = closedEx;
                throw closedEx;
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
            boolean forgetAfterOpen = false;
            synchronized (fresh.ioLock) {
                fresh.openInFlight = false;
                if (fresh.closed && fresh.teardownReceipt != null) {
                    forgetAfterOpen = true;
                }
            }
            if (forgetAfterOpen) {
                try {
                    drainLateForwardsIfAny(fresh.sessionId);
                } catch (RuntimeException | Error ex) {
                    if (openFailure != null) {
                        openFailure.addSuppressed(ex);
                    } else {
                        LOG.warn("Failed to drain late forwards after open for session {}", fresh.sessionId, ex);
                    }
                }
                try {
                    forwardRegistry.forgetSession(fresh.sessionId);
                } catch (RuntimeException | Error ex) {
                    if (openFailure != null) {
                        openFailure.addSuppressed(ex);
                    } else {
                        LOG.warn("Failed to forget session {} after open", fresh.sessionId, ex);
                    }
                }
            }
        }
    }

    /** Reads the current status of an open session, verifying owner, epoch, target, and expiration. */
    public DesktopSessionSnapshot status(String ownerId, String sessionId, long epoch) {
        LiveDesktopSession session = requireLiveSession(ownerId, sessionId, epoch);
        boolean persistExpired = false;
        boolean persistClosed = false;
        Throwable escaping = null;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                endpointLifecycle.requireTargetAt(session.targetId, session.targetRevision);
                Instant now = clock.instant();
                session.readiness = session.client.readState(now);
                session.idleExpiresAt = minInstant(session.expiresAt, now.plus(settings.idleTtl()));
                return session.snapshot();
            }
        } catch (DesktopFailureException ex) {
            escaping = ex;
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                persistExpired = true;
            } else if (ex.errorCode() == DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED) {
                persistClosed = true;
            }
            throw ex;
        } catch (RuntimeException | Error ex) {
            escaping = ex;
            throw ex;
        } finally {
            boolean exp = persistExpired || session.expired;
            boolean cls = persistClosed || (!exp && session.closed);
            persistLifecycleCleanup(session, exp, cls, escaping);
        }
    }

    /** Captures a PNG framebuffer observation and updates the active frame/geometry metadata. */
    public ObserveResult observe(String ownerId, String sessionId, long epoch) {
        LiveDesktopSession session = requireLiveSession(ownerId, sessionId, epoch);
        RfbClientPort activeClient;
        boolean enteredObserve = false;
        boolean persistExpired = false;
        boolean persistClosed = false;
        Throwable escaping = null;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                endpointLifecycle.requireTargetAt(session.targetId, session.targetRevision);
                activeClient = session.client;
                session.activeObserveCount++;
                enteredObserve = true;
            }
            DesktopFrame frame = activeClient.observe(settings.observeTimeout());
            synchronized (session.ioLock) {
                session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                enteredObserve = false;
                if (session.expired || !session.expiresAt.isAfter(clock.instant())) {
                    DesktopFailureException expiredEx = new DesktopFailureException(classifier.leaseExpired());
                    persistExpired = true;
                    disposeQuietlySuppressing(session, true, expiredEx);
                    throw expiredEx;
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
                    session.snapshot(),
                    session.lastFrameId,
                    frame.width(),
                    frame.height(),
                    frame.geometryRevision(),
                    frame.pngBytes()
                );
            }
        } catch (DesktopFailureException ex) {
            DesktopFailureException toThrow = ex;
            synchronized (session.ioLock) {
                if (enteredObserve) {
                    session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                    enteredObserve = false;
                }
                if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED || session.expired
                    || !session.expiresAt.isAfter(clock.instant())
                    || (!session.closed && !session.idleExpiresAt.isAfter(clock.instant()))) {
                    toThrow = new DesktopFailureException(classifier.leaseExpired(), ex);
                    persistExpired = true;
                    disposeQuietlySuppressing(session, true, toThrow);
                } else if (ex.errorCode() == DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED) {
                    persistClosed = true;
                    if (!session.closed) {
                        disposeQuietlySuppressing(session, false, ex);
                    }
                } else if (ex.errorCode() != DesktopErrorCode.DESKTOP_TIMEOUT && !session.closed) {
                    persistClosed = true;
                    disposeQuietlySuppressing(session, false, ex);
                }
            }
            escaping = toThrow;
            throw toThrow;
        } catch (RuntimeException | Error ex) {
            escaping = ex;
            synchronized (session.ioLock) {
                if (enteredObserve) {
                    session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                    enteredObserve = false;
                }
                if (!session.closed) {
                    persistClosed = true;
                    disposeQuietlySuppressing(session, false, ex);
                }
            }
            throw ex;
        } finally {
            if (enteredObserve) {
                synchronized (session.ioLock) {
                    session.activeObserveCount = Math.max(0, session.activeObserveCount - 1);
                }
            }
            boolean exp = persistExpired || session.expired;
            boolean cls = persistClosed || (!exp && session.closed);
            persistLifecycleCleanup(session, exp, cls, escaping);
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
            DesktopActions actions = inputDispatcher.buildAuthenticateActions(authAction, confirmed, secretValue);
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
        LiveDesktopSession session = sessions.get(sessionId);
        if (session == null) {
            return leaseSync.closeAbsentOrExpired(ownerId, sessionId, epoch, forwardRegistry);
        }
        verifySessionOwnerAndEpoch(session, ownerId, epoch);
        boolean persistExpired = false;
        boolean persistClosed = false;
        Throwable escaping = null;
        CloseResult result;
        try {
            synchronized (session.ioLock) {
                Instant now = clock.instant();
                if (!session.closed && session.isExpiredAt(now)) {
                    persistExpired = true;
                    disposeLocked(session, false, true, false);
                    result = null;
                } else {
                    persistClosed = true;
                    TeardownReceipt receipt = disposeLocked(session, true, false, false);
                    result = new CloseResult(session.closedSnapshot(), receipt);
                }
            }
        } catch (RuntimeException | Error ex) {
            escaping = ex;
            throw ex;
        } finally {
            persistLifecycleCleanup(session, persistExpired, persistClosed, escaping);
        }
        if (persistExpired) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        return result;
    }

    /** Closes every live session belonging to {@code ownerId}. */
    public List<TeardownReceipt> closeOwner(String ownerId) {
        validateOwnerId(ownerId);
        List<LiveDesktopSession> matching = new ArrayList<>();
        for (LiveDesktopSession session : sessions.values()) {
            if (session.ownerId.equals(ownerId)) {
                matching.add(session);
            }
        }
        return List.copyOf(closeSessions(matching));
    }

    /** Closes all live sessions and shuts down the asynchronous remote endpoint teardown executor. */
    public List<TeardownReceipt> closeAll() {
        int selfDepth = currentPreReserveDepth();
        List<LiveDesktopSession> all;
        CloseAllAttempt attempt;
        admissionLock.lock();
        try {
            shuttingDown = true;
            if (activeCloseAll != null) {
                CloseAllAttempt ongoing = activeCloseAll;
                if (ongoing.owner == Thread.currentThread()) {
                    return List.of();
                }
                awaitConditionBoundedLocked(closeAllFinished, () -> !ongoing.finished, "closeAll drain");
                if (ongoing.failure != null) {
                    throw rethrowCloseAllFailure(ongoing.failure);
                }
                return List.of();
            }
            attempt = new CloseAllAttempt(Thread.currentThread());
            activeCloseAll = attempt;
            try {
                awaitConditionBoundedLocked(preReserveDrained, () -> inFlightPreReserveOpens > selfDepth, "pre-reserve open drain");
                all = List.copyOf(sessions.values());
            } catch (RuntimeException | Error ex) {
                attempt.finished = true;
                attempt.failure = ex;
                if (activeCloseAll == attempt) {
                    activeCloseAll = null;
                }
                closeAllFinished.signalAll();
                throw ex;
            }
        } finally {
            admissionLock.unlock();
        }
        Throwable failure = null;
        List<TeardownReceipt> receipts = new ArrayList<>();
        try {
            failure = closeSessionsIsolated(all, receipts);
            try {
                receipts.addAll(forwardRegistry.teardownAll());
            } catch (RuntimeException | Error ex) {
                failure = recordOrSuppress(failure, ex);
            }
            try {
                endpointLifecycle.shutdown();
            } catch (RuntimeException | Error ex) {
                failure = recordOrSuppress(failure, ex);
            }
            if (failure == null) {
                return List.copyOf(receipts);
            }
        } catch (RuntimeException | Error ex) {
            failure = recordOrSuppress(failure, ex);
        } finally {
            admissionLock.lock();
            try {
                attempt.finished = true;
                attempt.failure = failure;
                if (activeCloseAll == attempt) {
                    activeCloseAll = null;
                }
                closeAllFinished.signalAll();
            } finally {
                admissionLock.unlock();
            }
        }
        throw rethrowCloseAllFailure(failure);
    }

    private List<TeardownReceipt> closeSessions(List<LiveDesktopSession> targets) {
        List<TeardownReceipt> receipts = new ArrayList<>(targets.size());
        Throwable failure = closeSessionsIsolated(targets, receipts);
        if (failure != null) {
            throw rethrowCloseAllFailure(failure);
        }
        return receipts;
    }

    private Throwable closeSessionsIsolated(
        List<LiveDesktopSession> targets,
        List<TeardownReceipt> receipts
    ) {
        Throwable failure = null;
        for (LiveDesktopSession session : targets) {
            try {
                synchronized (session.ioLock) {
                    receipts.add(disposeLocked(session, true, false, false));
                }
            } catch (RuntimeException | Error ex) {
                failure = recordOrSuppress(failure, ex);
            }
            try {
                leaseSync.closeQuietly(session.sessionId, session.epoch);
            } catch (RuntimeException | Error ex) {
                failure = recordOrSuppress(failure, ex);
            }
        }
        return failure;
    }

    private void awaitConditionBoundedLocked(Condition condition, BooleanSupplier stillWaiting, String phase) {
        long remaining = closeAllWaitTimeoutNanos();
        boolean interrupted = false;
        try {
            while (stillWaiting.getAsBoolean()) {
                if (remaining <= 0L) {
                    LOG.warn("Timed out waiting for {} during closeAll()", phase);
                    throw new IllegalStateException("Timed out waiting for " + phase + " during closeAll()");
                }
                try {
                    remaining = condition.awaitNanos(remaining);
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    long closeAllWaitTimeoutNanos() {
        long connectMs = clampDurationMillis(settings.connectTimeout());
        long doubledMs = connectMs > 60_000L ? 120_000L : connectMs * 2L;
        long waitMs = Math.clamp(doubledMs, 30_000L, 120_000L);
        return TimeUnit.MILLISECONDS.toNanos(waitMs);
    }

    private static long clampDurationMillis(Duration duration) {
        try {
            return Math.max(0L, duration.toMillis());
        } catch (ArithmeticException overflow) {
            return duration.isNegative() ? 0L : Long.MAX_VALUE;
        }
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    /**
     * Reaps expired and idle-timed-out desktop sessions, releasing capacity and expiring leases outside
     * {@code admissionLock} to maintain the global {@code session.ioLock -> admissionLock} lock order,
     * while offloading remote SSH endpoint teardown asynchronously so callers are never blocked.
     */
    public int reapExpiredSessions() {
        Instant now = clock.instant();
        List<LiveDesktopSession> candidates = new ArrayList<>();
        for (LiveDesktopSession session : sessions.values()) {
            if (session.isExpiredAt(now)) {
                candidates.add(session);
            }
        }
        int reaped = 0;
        Throwable failure = null;
        for (LiveDesktopSession session : candidates) {
            boolean shouldExpire = false;
            try {
                synchronized (session.ioLock) {
                    if (session.closed || sessions.get(session.sessionId) != session) {
                        continue;
                    }
                    Instant checkNow = clock.instant();
                    if (session.expiresAt.isAfter(checkNow)
                        && (session.activeObserveCount > 0 || session.idleExpiresAt.isAfter(checkNow))) {
                        continue;
                    }
                    shouldExpire = true;
                    disposeLocked(session, false, true, true);
                }
            } catch (RuntimeException | Error ex) {
                failure = recordOrSuppress(failure, ex);
            }
            if (shouldExpire) {
                try {
                    leaseSync.expireQuietly(session.sessionId);
                } catch (RuntimeException | Error ex) {
                    failure = recordOrSuppress(failure, ex);
                }
                reaped++;
            }
        }
        if (failure != null) {
            throw rethrowCloseAllFailure(failure);
        }
        return reaped;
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
        inputDispatcher.validateEnvelope(frameId, geometryRevision, sequence, requestKey, actions);
        LiveDesktopSession session = requireLiveSession(ownerId, sessionId, epoch);
        boolean persistExpired = false;
        boolean persistClosed = false;
        Throwable escaping = null;
        try {
            synchronized (session.ioLock) {
                ensureActive(session);
                endpointLifecycle.requireTargetAt(session.targetId, session.targetRevision);
                InputReceipt prepared = inputDispatcher.prepareAndValidateUnderLock(
                    session, frameId, geometryRevision, sequence, requestKey, actions, privateInput
                );
                if (prepared == null) {
                    return new InputOutcome(session.lastInputReceipt, session.snapshot());
                }
                try {
                    session.client.sendInput(actions);
                } catch (RuntimeException | Error ex) {
                    persistClosed = true;
                    disposeQuietlySuppressing(session, false, ex);
                    throw ex;
                }
                session.idleExpiresAt = minInstant(session.expiresAt, clock.instant().plus(settings.idleTtl()));
                return new InputOutcome(prepared, session.snapshot());
            }
        } catch (DesktopFailureException ex) {
            escaping = ex;
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                persistExpired = true;
            } else if (ex.errorCode() == DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED) {
                persistClosed = true;
            }
            throw ex;
        } catch (RuntimeException | Error ex) {
            escaping = ex;
            throw ex;
        } finally {
            boolean exp = persistExpired || session.expired;
            boolean cls = persistClosed || (!exp && session.closed);
            persistLifecycleCleanup(session, exp, cls, escaping);
        }
    }

    private DesktopSessionSnapshot recoverExistingSession(LiveDesktopSession existing, String ownerId) {
        if (!existing.ownerId.equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (!existing.readyFuture.isDone()) {
            try {
                existing.readyFuture.get(clampDurationMillis(settings.connectTimeout()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                throw new DesktopFailureException(classifier.startTimeout(), ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                    ex
                );
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof DesktopFailureException failureEx) {
                    throw failureEx;
                }
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, ""),
                    ex.getCause()
                );
            }
        }
        boolean persistExpired = false;
        boolean persistClosed = false;
        Throwable escaping = null;
        try {
            synchronized (existing.ioLock) {
                ensureActive(existing);
                return existing.snapshot();
            }
        } catch (DesktopFailureException ex) {
            escaping = ex;
            if (ex.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED) {
                persistExpired = true;
            } else if (ex.errorCode() == DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED) {
                persistClosed = true;
            }
            throw ex;
        } catch (RuntimeException | Error ex) {
            escaping = ex;
            throw ex;
        } finally {
            boolean exp = persistExpired || existing.expired;
            boolean cls = persistClosed || (!exp && existing.closed);
            persistLifecycleCleanup(existing, exp, cls, escaping);
        }
    }

    private LiveDesktopSession reserveLiveSlotOrJoin(LiveDesktopSession fresh) {
        LiveDesktopSession outcome = attemptReserveLiveSlot(fresh, false);
        if (outcome != null) {
            return outcome == fresh ? null : outcome;
        }
        reapExpiredSessions();
        outcome = attemptReserveLiveSlot(fresh, true);
        return outcome == fresh ? null : outcome;
    }

    private LiveDesktopSession attemptReserveLiveSlot(LiveDesktopSession fresh, boolean throwIfUnavailable) {
        admissionLock.lock();
        try {
            if (shuttingDown) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            LiveDesktopSession concurrentExisting = sessions.get(fresh.sessionId);
            if (concurrentExisting != null) {
                return concurrentExisting;
            }
            DesktopLeaseState retiredState = retiredSessions.get(fresh.sessionId);
            if (retiredState != null) {
                throw retiredLeaseFailure(retiredState);
            }
            if (activeResources.containsKey(fresh.resourceKey)) {
                if (throwIfUnavailable) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_RESOURCE_BUSY, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                return null;
            }
            long ownerCount = sessions.values().stream()
                .filter(s -> s.ownerId.equals(fresh.ownerId))
                .count();
            if (sessions.size() >= settings.maxSessions() || ownerCount >= settings.maxPerOwner()) {
                if (throwIfUnavailable) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_CAPACITY, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                return null;
            }
            Runnable hook = beforeReservePutForTest;
            if (hook != null) {
                hook.run();
            }
            boolean insertedSession = false;
            boolean insertedResource = false;
            try {
                sessions.put(fresh.sessionId, fresh);
                insertedSession = true;
                activeResources.put(fresh.resourceKey, fresh.sessionId);
                insertedResource = true;
                inFlightPreReserveOpens--;
                restorePreReserveDepth(currentPreReserveDepth() - 1);
                preReserveDrained.signalAll();
                return fresh;
            } catch (RuntimeException | Error ex) {
                if (insertedResource) {
                    activeResources.remove(fresh.resourceKey, fresh.sessionId);
                }
                if (insertedSession) {
                    sessions.remove(fresh.sessionId, fresh);
                }
                throw ex;
            }
        } finally {
            admissionLock.unlock();
        }
    }

    private int currentPreReserveDepth() {
        Integer depth = preReserveDepth.get();
        return depth != null ? depth : 0;
    }

    private void restorePreReserveDepth(int depth) {
        if (depth <= 0) {
            preReserveDepth.remove();
        } else {
            preReserveDepth.set(depth);
        }
    }

    private void acquirePreReserveSlot() {
        int prevDepth = currentPreReserveDepth();
        preReserveDepth.set(prevDepth + 1);
        boolean acquired = false;
        try {
            admissionLock.lock();
            try {
                if (shuttingDown) {
                    throw terminationFailure(false);
                }
                inFlightPreReserveOpens++;
                acquired = true;
            } finally {
                admissionLock.unlock();
            }
        } finally {
            if (!acquired) {
                restorePreReserveDepth(prevDepth);
            }
        }
    }

    private void releasePreReserveSlot() {
        admissionLock.lock();
        try {
            inFlightPreReserveOpens--;
            restorePreReserveDepth(currentPreReserveDepth() - 1);
            preReserveDrained.signalAll();
        } finally {
            admissionLock.unlock();
        }
    }

    private void cleanupUnreservedLease(DesktopLeaseRecord lease, boolean expired) {
        DesktopLeaseState terminalState;
        admissionLock.lock();
        try {
            if (sessions.containsKey(lease.sessionId())) {
                return;
            }
            DesktopLeaseState existingRetired = retiredSessions.get(lease.sessionId());
            if (existingRetired != null) {
                terminalState = existingRetired;
            } else {
                terminalState = expired ? DesktopLeaseState.EXPIRED : DesktopLeaseState.CLOSED;
                recordRetiredSessionLocked(lease.sessionId(), terminalState);
            }
        } finally {
            admissionLock.unlock();
        }
        if (terminalState == DesktopLeaseState.EXPIRED) {
            leaseSync.expireQuietly(lease.sessionId());
        } else {
            leaseSync.closeQuietly(lease.sessionId(), lease.epoch());
        }
    }

    private void recordRetiredSessionLocked(String sessionId, DesktopLeaseState terminalState) {
        retiredSessions.remove(sessionId);
        retiredSessions.put(sessionId, terminalState);
        while (retiredSessions.size() > maxRetiredSessions) {
            Iterator<String> iterator = retiredSessions.keySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    private DesktopFailureException retiredLeaseFailure(DesktopLeaseState state) {
        if (state == DesktopLeaseState.EXPIRED) {
            return new DesktopFailureException(classifier.leaseExpired());
        }
        return new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
        );
    }

    private void cleanupFailedOpen(LiveDesktopSession fresh, Throwable openFailure) {
        boolean expiredOpen = fresh.expired || (openFailure instanceof DesktopFailureException dfe
            && dfe.errorCode() == DesktopErrorCode.DESKTOP_EXPIRED);
        if (openFailure != null && !fresh.readyFuture.isDone()) {
            fresh.readyFuture.completeExceptionally(openFailure);
        }
        try {
            synchronized (fresh.ioLock) {
                try {
                    disposeLocked(fresh, false, expiredOpen, false);
                } catch (RuntimeException | Error ex) {
                    if (openFailure != null) {
                        openFailure.addSuppressed(ex);
                    } else {
                        LOG.warn("Failed to dispose session {} during failed-open cleanup", fresh.sessionId, ex);
                    }
                }
                expiredOpen = expiredOpen || fresh.expired;
            }
        } finally {
            try {
                if (expiredOpen) {
                    leaseSync.expireQuietly(fresh.sessionId);
                } else {
                    leaseSync.closeQuietly(fresh.sessionId, fresh.epoch);
                }
            } catch (RuntimeException | Error ex) {
                if (openFailure != null) {
                    openFailure.addSuppressed(ex);
                } else {
                    LOG.warn("Failed to persist lease cleanup for session {}", fresh.sessionId, ex);
                }
            }
        }
    }

    private void disposeQuietlySuppressing(
        LiveDesktopSession session,
        boolean expired,
        Throwable primary
    ) {
        try {
            disposeLocked(session, false, expired, false);
        } catch (RuntimeException | Error disposeEx) {
            primary.addSuppressed(disposeEx);
        }
    }

    private DesktopFailureException terminationFailure(boolean expired) {
        return new DesktopFailureException(
            expired
                ? classifier.leaseExpired()
                : classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
        );
    }

    private TeardownReceipt disposeLocked(
        LiveDesktopSession session,
        boolean attemptInputRelease,
        boolean expired,
        boolean asyncEndpointRelease
    ) {
        if (session.teardownReceipt != null) {
            return session.teardownReceipt;
        }
        session.closed = true;
        if (expired) {
            session.expired = true;
        }
        session.lifecycle = LiveDesktopSession.Lifecycle.CLOSED;
        if (!session.readyFuture.isDone()) {
            session.readyFuture.completeExceptionally(terminationFailure(expired));
        }
        session.cancelSource.cancel();
        boolean releaseSent = false;
        TeardownReceipt receipt = new TeardownReceipt(TeardownStatus.FAILED, false, false, 0, 0, "teardown_error", "teardown aborted");
        Throwable primary = null;
        try {
            try {
                if (attemptInputRelease && session.client != null) {
                    try {
                        releaseSent = session.client.releaseHeldInputs();
                    } catch (RuntimeException ex) {
                        LOG.debug("Failed to release held desktop inputs during close of session {}", session.sessionId, ex);
                    }
                }
            } catch (RuntimeException | Error ex) {
                primary = ex;
            } finally {
                try {
                    closeQuietly(session.client);
                } catch (RuntimeException | Error ex) {
                    primary = recordOrSuppress(primary, ex);
                }
                try {
                    receipt = forwardRegistry.teardownSession(session.sessionId, releaseSent);
                } catch (RuntimeException | Error ex) {
                    primary = recordOrSuppress(primary, ex);
                }
                try {
                    ManagedXvncEndpoint endpoint = session.managedEndpoint;
                    if (endpoint != null && session.backend == DesktopLeaseBackend.XVNC) {
                        if (asyncEndpointRelease) {
                            endpointLifecycle.releaseEndpointAsync(session.target, session.targetRevision, endpoint, session.sessionId);
                        } else {
                            endpointLifecycle.releaseEndpointSync(session.target, session.targetRevision, endpoint, session.sessionId);
                        }
                    }
                } catch (RuntimeException | Error ex) {
                    primary = recordOrSuppress(primary, ex);
                }
            }
        } finally {
            session.teardownReceipt = receipt;
            admissionLock.lock();
            try {
                sessions.remove(session.sessionId, session);
                activeResources.remove(session.resourceKey, session.sessionId);
                recordRetiredSessionLocked(
                    session.sessionId,
                    session.expired ? DesktopLeaseState.EXPIRED : DesktopLeaseState.CLOSED
                );
            } finally {
                admissionLock.unlock();
            }
            if (!session.openInFlight) {
                try {
                    forwardRegistry.forgetSession(session.sessionId);
                } catch (RuntimeException | Error ex) {
                    primary = recordOrSuppress(primary, ex);
                }
            }
        }
        if (primary != null) {
            throw rethrowCloseAllFailure(primary);
        }
        return receipt;
    }

    private static Throwable recordOrSuppress(Throwable primary, Throwable next) {
        if (primary == null) {
            return next;
        }
        if (primary != next) {
            primary.addSuppressed(next);
        }
        return primary;
    }

    private static RuntimeException rethrowCloseAllFailure(Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        throw new IllegalStateException("Concurrent closeAll() failed", failure);
    }

    private void drainLateForwardsIfAny(String sessionId) {
        if (forwardRegistry.activeForwardCount(sessionId) > 0) {
            forwardRegistry.teardownSession(sessionId, false);
        }
    }

    private LiveDesktopSession requireLiveSession(String ownerId, String sessionId, long epoch) {
        validateOwnerId(ownerId);
        Objects.requireNonNull(sessionId, "sessionId");
        LiveDesktopSession session = sessions.get(sessionId);
        if (session == null) {
            throw leaseSync.resolveAbsentSessionFailure(ownerId, sessionId, epoch);
        }
        verifySessionOwnerAndEpoch(session, ownerId, epoch);
        return session;
    }

    private void verifySessionOwnerAndEpoch(LiveDesktopSession session, String ownerId, long epoch) {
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
    }

    private void ensureActive(LiveDesktopSession session) {
        if (session.expired) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        if (session.closed || session.lifecycle != LiveDesktopSession.Lifecycle.READY) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        Instant now = clock.instant();
        if (session.isExpiredAt(now)) {
            disposeLocked(session, false, true, false);
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        if (session.client == null || session.client.isClosed()) {
            disposeLocked(session, false, false, false);
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
    }

    private void persistLifecycleCleanup(LiveDesktopSession session, boolean persistExpired, boolean persistClosed, Throwable primary) {
        try {
            if (persistExpired) {
                leaseSync.expireQuietly(session.sessionId);
            } else if (persistClosed) {
                leaseSync.closeQuietly(session.sessionId, session.epoch);
            }
        } catch (RuntimeException | Error ex) {
            if (primary != null) {
                primary.addSuppressed(ex);
            } else {
                throw ex;
            }
        }
    }

    private void validateOwnerId(String ownerId) {
        if (ownerId == null || ownerId.isEmpty() || ownerId.length() > DesktopBinding.MAX_OWNER_LENGTH
            || Utf8Text.hasInvalidOrHiddenCharacters(ownerId)) {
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
