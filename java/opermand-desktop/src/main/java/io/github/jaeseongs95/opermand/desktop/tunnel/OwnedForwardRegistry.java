package io.github.jaeseongs95.opermand.desktop.tunnel;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.model.TeardownStatus;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;

/**
 * Deterministic SSH local-forward ownership tracker and teardown verifier.
 * Every {@link ForwardHandle} opened for a desktop session is bound to that session's id; closing the
 * session releases every owned forward, awaits cleanup confirmation, and reports an explicit
 * {@link TeardownReceipt} ({@link TeardownStatus#CLEAN}, {@link TeardownStatus#PARTIAL}, or
 * {@link TeardownStatus#FAILED}). Late forwards arriving after close are released immediately.
 */
public final class OwnedForwardRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(OwnedForwardRegistry.class);
    static final int MAX_RETAINED_CLOSED_RECEIPTS = 1024;

    private final DesktopFailureClassifier classifier;
    private final Clock clock;
    private final Map<String, SessionForwards> sessions = new ConcurrentHashMap<>();
    private final Deque<String> closedOrder = new ArrayDeque<>();

    private static final class SessionForwards {
        private final Object lock = new Object();
        private final List<ForwardHandle> handles = new ArrayList<>();
        private boolean closed;
        private CompletableFuture<TeardownReceipt> teardownFuture;
    }

    public OwnedForwardRegistry(DesktopFailureClassifier classifier, Clock clock) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Opens an SSH local forward via {@link RemoteForwarder} and binds its ownership to {@code sessionId}.
     * Separates lease expiration ({@code DESKTOP_EXPIRED}) from forward startup deadline ({@code DESKTOP_START_TIMEOUT}).
     */
    public ForwardHandle openAndTrack(
        String sessionId,
        RemoteForwarder forwarder,
        ForwardRequest request,
        ExecutionControl control,
        Instant leaseExpiresAt
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(forwarder, "forwarder");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(control, "control");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");

        if (!leaseExpiresAt.isAfter(clock.instant())) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        SessionForwards ownership = sessions.computeIfAbsent(sessionId, ignored -> new SessionForwards());
        synchronized (ownership.lock) {
            if (ownership.closed) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
        }

        ForwardOpenResult result = forwarder.open(request, control);
        return switch (result) {
            case ForwardOpenResult.Opened opened -> attachHandle(sessionId, ownership, opened.handle(), leaseExpiresAt);
            case ForwardOpenResult.Refused refused -> throw mapRefusal(refused.cause(), leaseExpiresAt);
            case ForwardOpenResult.Unconfirmed _ -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, "")
            );
        };
    }

    /** Registers an already-opened {@link ForwardHandle} under {@code sessionId}. */
    public void register(String sessionId, ForwardHandle handle) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(handle, "handle");
        SessionForwards ownership = sessions.computeIfAbsent(sessionId, ignored -> new SessionForwards());
        boolean reject;
        synchronized (ownership.lock) {
            reject = ownership.closed;
            if (!reject) {
                ownership.handles.add(handle);
            }
        }
        if (reject) {
            releaseQuietly(handle);
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
    }

    /**
     * Closes every SSH forward owned by {@code sessionId}, waits for {@link ForwardHandle#release()}
     * confirmation, and returns an idempotent {@link TeardownReceipt}.
     */
    public TeardownReceipt teardownSession(String sessionId, boolean releaseSent) {
        Objects.requireNonNull(sessionId, "sessionId");
        SessionForwards ownership = sessions.computeIfAbsent(sessionId, ignored -> new SessionForwards());
        CompletableFuture<TeardownReceipt> existingFuture = null;
        CompletableFuture<TeardownReceipt> ownedFuture = null;
        List<ForwardHandle> toRelease = List.of();
        synchronized (ownership.lock) {
            if (ownership.teardownFuture != null) {
                existingFuture = ownership.teardownFuture;
            } else {
                ownership.closed = true;
                toRelease = List.copyOf(ownership.handles);
                ownership.handles.clear();
                ownedFuture = new CompletableFuture<>();
                ownership.teardownFuture = ownedFuture;
            }
        }
        if (existingFuture != null) {
            return existingFuture.join();
        }

        TeardownReceipt receipt;
        try {
            receipt = releaseTrackedHandles(toRelease, releaseSent);
            ownedFuture.complete(receipt);
        } catch (RuntimeException | Error ex) {
            ownedFuture.completeExceptionally(ex);
            throw ex;
        } finally {
            retainOrEvictClosedReceipt(sessionId);
        }
        return receipt;
    }

    private TeardownReceipt releaseTrackedHandles(List<ForwardHandle> toRelease, boolean releaseSent) {
        int closedCount = 0;
        int incompleteCount = 0;
        Throwable primaryFailure = null;
        for (ForwardHandle handle : toRelease) {
            try {
                CleanupState state = releaseAndConfirm(handle);
                if (state == CleanupState.COMPLETE) {
                    closedCount++;
                } else {
                    incompleteCount++;
                }
            } catch (RuntimeException | Error ex) {
                incompleteCount++;
                if (primaryFailure == null) {
                    primaryFailure = ex;
                } else {
                    primaryFailure.addSuppressed(ex);
                }
            }
        }
        if (primaryFailure != null) {
            if (primaryFailure instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) primaryFailure;
        }

        TeardownStatus status;
        String cleanupErrorCode;
        String detail;
        if (incompleteCount == 0) {
            status = TeardownStatus.CLEAN;
            cleanupErrorCode = null;
            detail = "Confirmed cleanup of " + closedCount + " owned SSH local forward(s).";
        } else if (closedCount > 0) {
            status = TeardownStatus.PARTIAL;
            cleanupErrorCode = DesktopErrorCode.DESKTOP_TUNNEL_CLEANUP_UNKNOWN.name();
            detail = "Partial SSH forward teardown: " + closedCount + " closed, " + incompleteCount + " unconfirmed.";
        } else {
            status = TeardownStatus.FAILED;
            cleanupErrorCode = DesktopErrorCode.DESKTOP_TUNNEL_CLEANUP_UNKNOWN.name();
            detail = "SSH forward teardown failed: " + incompleteCount + " forward(s) could not be confirmed closed.";
        }
        return new TeardownReceipt(
            status,
            releaseSent,
            false,
            closedCount,
            incompleteCount,
            cleanupErrorCode,
            detail
        );
    }

    private void retainOrEvictClosedReceipt(String sessionId) {
        synchronized (closedOrder) {
            closedOrder.remove(sessionId);
            closedOrder.addLast(sessionId);
            int attempts = closedOrder.size();
            while (closedOrder.size() > MAX_RETAINED_CLOSED_RECEIPTS && attempts-- > 0) {
                String oldest = closedOrder.pollFirst();
                if (oldest == null) {
                    break;
                }
                if (oldest.equals(sessionId)) {
                    closedOrder.addLast(oldest);
                    continue;
                }
                SessionForwards oldOwnership = sessions.get(oldest);
                if (oldOwnership == null) {
                    continue;
                }
                boolean evicted = false;
                synchronized (oldOwnership.lock) {
                    if (oldOwnership.closed
                        && oldOwnership.handles.isEmpty()
                        && oldOwnership.teardownFuture != null
                        && oldOwnership.teardownFuture.isDone()) {
                        evicted = sessions.remove(oldest, oldOwnership);
                    }
                }
                if (!evicted) {
                    closedOrder.addLast(oldest);
                }
            }
        }
    }

    /** Tears down every tracked session and returns their receipts. */
    public List<TeardownReceipt> teardownAll() {
        List<String> ids = List.copyOf(sessions.keySet());
        List<TeardownReceipt> receipts = new ArrayList<>(ids.size());
        Throwable primaryFailure = null;
        for (String id : ids) {
            try {
                receipts.add(teardownSession(id, false));
            } catch (RuntimeException | Error ex) {
                if (primaryFailure == null) {
                    primaryFailure = ex;
                } else {
                    primaryFailure.addSuppressed(ex);
                }
            }
        }
        if (primaryFailure instanceof Error error) {
            throw error;
        }
        if (primaryFailure != null) {
            throw (RuntimeException) primaryFailure;
        }
        return List.copyOf(receipts);
    }

    /** Returns the number of currently active (non-released) forwards tracked for {@code sessionId}. */
    public int activeForwardCount(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        SessionForwards ownership = sessions.get(sessionId);
        if (ownership == null) {
            return 0;
        }
        synchronized (ownership.lock) {
            return ownership.handles.size();
        }
    }

    /** Removes stored teardown metadata once the caller has finished observing the closed session. */
    public void forgetSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        SessionForwards ownership = sessions.get(sessionId);
        if (ownership == null) {
            return;
        }
        boolean removed = false;
        synchronized (ownership.lock) {
            if (ownership.closed
                && ownership.handles.isEmpty()
                && ownership.teardownFuture != null
                && ownership.teardownFuture.isDone()) {
                removed = sessions.remove(sessionId, ownership);
            }
        }
        if (removed) {
            synchronized (closedOrder) {
                closedOrder.remove(sessionId);
            }
        }
    }

    private ForwardHandle attachHandle(
        String sessionId,
        SessionForwards ownership,
        ForwardHandle handle,
        Instant leaseExpiresAt
    ) {
        boolean releaseNow;
        synchronized (ownership.lock) {
            releaseNow = ownership.closed || !leaseExpiresAt.isAfter(clock.instant());
            if (!releaseNow) {
                ownership.handles.add(handle);
            }
        }
        if (releaseNow) {
            releaseQuietly(handle);
            if (!leaseExpiresAt.isAfter(clock.instant())) {
                throw new DesktopFailureException(classifier.leaseExpired());
            }
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        LOG.debug("Bound SSH forward on loopback port {} to desktop session {}", handle.localPort(), sessionId);
        return handle;
    }

    private DesktopFailureException mapRefusal(TransferFailureCause cause, Instant leaseExpiresAt) {
        if (!leaseExpiresAt.isAfter(clock.instant())) {
            return new DesktopFailureException(classifier.leaseExpired());
        }
        return switch (cause) {
            case DEADLINE -> new DesktopFailureException(classifier.startTimeout());
            case CANCELLED -> new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case CONNECT_FAILED, CHANNEL_OPEN_FAILED, TRANSPORT_LOST, LOCAL_IO_FAILED -> new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        };
    }

    private CleanupState releaseAndConfirm(ForwardHandle handle) {
        try {
            CleanupState state = handle.release();
            return state != null ? state : CleanupState.INCOMPLETE;
        } catch (RuntimeException ex) {
            LOG.warn("Exception while releasing owned SSH forward", ex);
            return CleanupState.INCOMPLETE;
        }
    }

    private void releaseQuietly(ForwardHandle handle) {
        try {
            handle.release();
        } catch (RuntimeException ex) {
            LOG.warn("Failed to release rejected/late SSH forward", ex);
        }
    }
}
