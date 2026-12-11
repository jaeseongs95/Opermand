package io.github.jaeseongs95.opermand.desktop.tunnel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.model.TeardownStatus;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

class OwnedForwardRegistryTest {

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final TargetRevision REV = TargetRevision.of("a".repeat(64));

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();
    private final Clock fixedClock = Clock.fixed(T0, ZoneOffset.UTC);

    @Test
    @DisplayName("tracks owned forwards and confirms CLEAN teardown idempotently")
    void tracksAndConfirmsCleanTeardown() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger releases = new AtomicInteger();
        RemoteForwarder forwarder = (req, ctrl) -> new ForwardOpenResult.Opened(handle(41001, CleanupState.COMPLETE, releases));

        ForwardHandle opened = registry.openAndTrack("sess-1", forwarder, forwardRequest(), control(), T0.plusSeconds(60));
        assertThat(opened.localPort()).isEqualTo(41001);
        assertThat(registry.activeForwardCount("sess-1")).isEqualTo(1);
        assertThat(registry.activeForwardCount("unknown")).isZero();

        TeardownReceipt first = registry.teardownSession("sess-1", true);
        TeardownReceipt second = registry.teardownSession("sess-1", false);
        assertThat(first.status()).isEqualTo(TeardownStatus.CLEAN);
        assertThat(first.isClean()).isTrue();
        assertThat(first.releaseSent()).isTrue();
        assertThat(first.logout()).isFalse();
        assertThat(first.closedForwards()).isEqualTo(1);
        assertThat(first.incompleteForwards()).isZero();
        assertThat(first.cleanupErrorCode()).isNull();
        assertThat(second).isEqualTo(first);
        assertThat(releases.get()).isEqualTo(1);
        assertThat(registry.activeForwardCount("sess-1")).isZero();

        registry.forgetSession("sess-1");
        registry.forgetSession("missing");
    }

    @Test
    @DisplayName("distinguishes PARTIAL and FAILED teardown when forward cleanup is unconfirmed")
    void reportsPartialAndFailedTeardown() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger releases = new AtomicInteger();

        registry.register("sess-partial", handle(41002, CleanupState.COMPLETE, releases));
        registry.register("sess-partial", handle(41003, CleanupState.INCOMPLETE, releases));

        TeardownReceipt partial = registry.teardownSession("sess-partial", true);
        assertThat(partial.status()).isEqualTo(TeardownStatus.PARTIAL);
        assertThat(partial.closedForwards()).isEqualTo(1);
        assertThat(partial.incompleteForwards()).isEqualTo(1);
        assertThat(partial.cleanupErrorCode()).isEqualTo("DESKTOP_TUNNEL_CLEANUP_UNKNOWN");

        registry.register("sess-failed", new ForwardHandle() {
            @Override
            public int localPort() {
                return 41004;
            }

            @Override
            public CleanupState release() {
                releases.incrementAndGet();
                throw new IllegalStateException("channel stuck");
            }
        });

        TeardownReceipt failed = registry.teardownSession("sess-failed", false);
        assertThat(failed.status()).isEqualTo(TeardownStatus.FAILED);
        assertThat(failed.closedForwards()).isZero();
        assertThat(failed.incompleteForwards()).isEqualTo(1);
        assertThat(failed.cleanupErrorCode()).isEqualTo("DESKTOP_TUNNEL_CLEANUP_UNKNOWN");
        assertThat(releases.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("releases late or post-close forwards immediately without leaving orphans")
    void releasesLateAndPostCloseForwardsImmediately() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger lateReleases = new AtomicInteger();

        // Session is torn down while forwarder.open() is in flight
        RemoteForwarder racingForwarder = (req, ctrl) -> {
            registry.teardownSession("sess-race", false);
            return new ForwardOpenResult.Opened(handle(41005, CleanupState.COMPLETE, lateReleases));
        };

        assertThatThrownBy(() -> registry.openAndTrack("sess-race", racingForwarder, forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(lateReleases.get()).isEqualTo(1);
        assertThat(registry.activeForwardCount("sess-race")).isZero();

        // Already closed session rejects new opens and register calls
        assertThatThrownBy(() -> registry.openAndTrack("sess-race", (r, c) -> new ForwardOpenResult.Opened(handle(1, CleanupState.COMPLETE, lateReleases)),
            forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));

        assertThatThrownBy(() -> registry.register("sess-race", handle(41006, CleanupState.COMPLETE, lateReleases)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(lateReleases.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("separates lease expiration (DESKTOP_EXPIRED) from forward start deadline (DESKTOP_START_TIMEOUT)")
    void separatesLeaseExpirationFromForwardStartDeadline() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        RemoteForwarder deadlineForwarder = (req, ctrl) -> new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE);

        assertThatThrownBy(() -> registry.openAndTrack("sess-timeout", deadlineForwarder, forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT));

        assertThatThrownBy(() -> registry.openAndTrack("sess-expired", deadlineForwarder, forwardRequest(), control(), T0))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        RemoteForwarder refusedChannel = (req, ctrl) -> new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED);
        assertThatThrownBy(() -> registry.openAndTrack("sess-refused", refusedChannel, forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE));

        RemoteForwarder cancelled = (req, ctrl) -> new ForwardOpenResult.Refused(TransferFailureCause.CANCELLED);
        assertThatThrownBy(() -> registry.openAndTrack("sess-cancel", cancelled, forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));

        RemoteForwarder unconfirmed = (req, ctrl) -> new ForwardOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost());
        assertThatThrownBy(() -> registry.openAndTrack("sess-unconfirmed", unconfirmed, forwardRequest(), control(), T0.plusSeconds(60)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED));

        assertThat(registry.teardownAll()).isNotEmpty();
    }

    @Test
    @DisplayName("handles mid-flight lease expiry, null cleanup state, throwing quiet release, and forgetSession on open sessions")
    void handlesMidFlightExpiryNullCleanupAndOpenForget() {
        var now = new java.util.concurrent.atomic.AtomicReference<>(T0);
        Clock steppingClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, steppingClock);
        AtomicInteger releases = new AtomicInteger();

        // Lease expires while forwarder.open() returns Opened -> releases handle quietly and throws DESKTOP_EXPIRED
        Instant deadline = T0.plusSeconds(10);
        RemoteForwarder expiringOpened = (req, ctrl) -> {
            now.set(T0.plusSeconds(20));
            return new ForwardOpenResult.Opened(handle(42001, CleanupState.COMPLETE, releases));
        };
        assertThatThrownBy(() -> registry.openAndTrack("sess-exp-open", expiringOpened, forwardRequest(), control(), deadline))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
        assertThat(releases.get()).isEqualTo(1);

        // Lease expires while forwarder.open() returns Refused -> maps refusal to DESKTOP_EXPIRED
        now.set(T0);
        RemoteForwarder expiringRefused = (req, ctrl) -> {
            now.set(T0.plusSeconds(20));
            return new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE);
        };
        assertThatThrownBy(() -> registry.openAndTrack("sess-exp-refused", expiringRefused, forwardRequest(), control(), deadline))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // forgetSession on an open session does not remove active handles; null CleanupState maps to INCOMPLETE
        now.set(T0);
        registry.register("sess-null-state", handle(42002, null, releases));
        registry.forgetSession("sess-null-state");
        assertThat(registry.activeForwardCount("sess-null-state")).isEqualTo(1);
        TeardownReceipt nullStateReceipt = registry.teardownSession("sess-null-state", false);
        assertThat(nullStateReceipt.status()).isEqualTo(TeardownStatus.FAILED);
        assertThat(nullStateReceipt.incompleteForwards()).isEqualTo(1);

        // Rejecting late handle whose release() throws RuntimeException is swallowed cleanly
        ForwardHandle throwingLate = new ForwardHandle() {
            @Override
            public int localPort() {
                return 42003;
            }

            @Override
            public CleanupState release() {
                releases.incrementAndGet();
                throw new IllegalStateException("close failed");
            }
        };
        assertThatThrownBy(() -> registry.register("sess-null-state", throwingLate))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
    }

    @Test
    @DisplayName("evicts oldest closed teardown receipts beyond retention bound while preserving newest closed tombstones")
    void evictsOldestClosedReceiptsBeyondRetentionLimitAndHandlesOpenForget() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        int total = OwnedForwardRegistry.MAX_RETAINED_CLOSED_RECEIPTS + 5;
        for (int i = 0; i < total; i++) {
            TeardownReceipt receipt = registry.teardownSession("evict-" + i, true);
            assertThat(receipt.status()).isEqualTo(TeardownStatus.CLEAN);
            assertThat(receipt.releaseSent()).isTrue();
        }

        // Most recently closed session still retains its idempotent receipt and rejects late forwards.
        String newest = "evict-" + (total - 1);
        TeardownReceipt retained = registry.teardownSession(newest, false);
        assertThat(retained.releaseSent()).isTrue();
        AtomicInteger lateReleases = new AtomicInteger();
        assertThatThrownBy(() -> registry.register(newest, handle(43001, CleanupState.COMPLETE, lateReleases)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(lateReleases.get()).isEqualTo(1);

        // Oldest closed session was evicted to keep memory bounded, so tearing it down again produces a fresh receipt.
        TeardownReceipt evictedRecreated = registry.teardownSession("evict-0", false);
        assertThat(evictedRecreated.status()).isEqualTo(TeardownStatus.CLEAN);
        assertThat(evictedRecreated.releaseSent()).isFalse();

        // Explicitly forgetting a closed session removes its tombstone; forgetting again is a no-op.
        registry.forgetSession(newest);
        registry.forgetSession(newest);
        assertThat(registry.teardownSession(newest, false).releaseSent()).isFalse();
    }

    private static ForwardRequest forwardRequest() {
        RemoteTarget target = new RemoteTarget(new TargetId("linux"), REV, new ProfileAlias("write"), AccessMode.READ_WRITE);
        return new ForwardRequest(target, "127.0.0.1", 5900, new ExecutionLimits(Duration.ofSeconds(5), Duration.ofSeconds(2), ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM));
    }

    private static ExecutionControl control() {
        return new ExecutionControl(new CancelSource(), () -> { });
    }

    private static ForwardHandle handle(int port, CleanupState state, AtomicInteger releases) {
        return new ForwardHandle() {
            @Override
            public int localPort() {
                return port;
            }

            @Override
            public CleanupState release() {
                releases.incrementAndGet();
                return state;
            }
        };
    }
}
