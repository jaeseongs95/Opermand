package io.github.jaeseongs95.opermand.desktop.tunnel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OwnedForwardRegistryTest {

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final TargetRevision REV = TargetRevision.of("a".repeat(64));

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();
    private final Clock fixedClock = Clock.fixed(T0, ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3569")
    @Test
    @DisplayName("tracks owned forwards and confirms CLEAN teardown idempotently")
    void tracksAndConfirmsCleanTeardown() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger releases = new AtomicInteger();
        RemoteForwarder forwarder = (_, _) -> new ForwardOpenResult.Opened(handle(41001, CleanupState.COMPLETE, releases));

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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3570")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3571")
    @Test
    @DisplayName("releases late or post-close forwards immediately without leaving orphans")
    void releasesLateAndPostCloseForwardsImmediately() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger lateReleases = new AtomicInteger();

        // Session is torn down while forwarder.open() is in flight
        RemoteForwarder racingForwarder = (_, _) -> {
            registry.teardownSession("sess-race", false);
            return new ForwardOpenResult.Opened(handle(41005, CleanupState.COMPLETE, lateReleases));
        };

        assertOpenAndTrackFails(registry, "sess-race", racingForwarder, T0.plusSeconds(60), DesktopErrorCode.DESKTOP_CLOSED);
        assertThat(lateReleases.get()).isEqualTo(1);
        assertThat(registry.activeForwardCount("sess-race")).isZero();

        // Already closed session rejects new opens and register calls
        assertOpenAndTrackFails(
            registry,
            "sess-race",
            (_, _) -> new ForwardOpenResult.Opened(handle(1, CleanupState.COMPLETE, lateReleases)),
            T0.plusSeconds(60),
            DesktopErrorCode.DESKTOP_CLOSED
        );

        assertThatThrownBy(() -> registry.register("sess-race", handle(41006, CleanupState.COMPLETE, lateReleases)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(lateReleases.get()).isEqualTo(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3572")
    @Test
    @DisplayName("separates lease expiration (DESKTOP_EXPIRED) from forward start deadline (DESKTOP_START_TIMEOUT)")
    void separatesLeaseExpirationFromForwardStartDeadline() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        RemoteForwarder deadlineForwarder = (_, _) -> new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE);

        assertOpenAndTrackFails(registry, "sess-timeout", deadlineForwarder, T0.plusSeconds(60), DesktopErrorCode.DESKTOP_START_TIMEOUT);

        assertOpenAndTrackFails(registry, "sess-expired", deadlineForwarder, T0, DesktopErrorCode.DESKTOP_EXPIRED);

        RemoteForwarder refusedChannel = (_, _) -> new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED);
        assertOpenAndTrackFails(registry, "sess-refused", refusedChannel, T0.plusSeconds(60), DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE);

        RemoteForwarder cancelled = (_, _) -> new ForwardOpenResult.Refused(TransferFailureCause.CANCELLED);
        assertOpenAndTrackFails(registry, "sess-cancel", cancelled, T0.plusSeconds(60), DesktopErrorCode.DESKTOP_CLOSED);

        RemoteForwarder unconfirmed = (_, _) -> new ForwardOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost());
        assertOpenAndTrackFails(registry, "sess-unconfirmed", unconfirmed, T0.plusSeconds(60), DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);

        assertThat(registry.teardownAll()).hasSize(4);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3573")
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
        RemoteForwarder expiringOpened = (_, _) -> {
            now.set(T0.plusSeconds(20));
            return new ForwardOpenResult.Opened(handle(42001, CleanupState.COMPLETE, releases));
        };
        assertOpenAndTrackFails(registry, "sess-exp-open", expiringOpened, deadline, DesktopErrorCode.DESKTOP_EXPIRED);
        assertThat(releases.get()).isEqualTo(1);

        // Lease expires while forwarder.open() returns Refused -> maps refusal to DESKTOP_EXPIRED
        now.set(T0);
        RemoteForwarder expiringRefused = (_, _) -> {
            now.set(T0.plusSeconds(20));
            return new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE);
        };
        assertOpenAndTrackFails(registry, "sess-exp-refused", expiringRefused, deadline, DesktopErrorCode.DESKTOP_EXPIRED);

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
        int releasesBeforeLate = releases.get();
        assertThatThrownBy(() -> registry.register("sess-null-state", throwingLate))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_CLOSED));
        assertThat(releases.get()).isEqualTo(releasesBeforeLate + 1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3574")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3575")
    @Test
    @DisplayName("concurrent teardownSession and teardownAll callers join in-flight forward release and receive the identical final receipt")
    void concurrentTeardownJoinsInFlightReleaseAndNeverReturnsFalseClean() throws Exception {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        CountDownLatch releaseStarted = new CountDownLatch(1);
        CountDownLatch finishRelease = new CountDownLatch(1);
        AtomicInteger releaseCalls = new AtomicInteger();

        registry.register("sess-concurrent-fail", new ForwardHandle() {
            @Override
            public int localPort() {
                return 43201;
            }

            @Override
            public CleanupState release() {
                releaseCalls.incrementAndGet();
                releaseStarted.countDown();
                try {
                    assertThat(finishRelease.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return CleanupState.INCOMPLETE;
            }
        });

        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            Future<TeardownReceipt> first = pool.submit(() -> registry.teardownSession("sess-concurrent-fail", true));
            assertThat(releaseStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // forgetSession while teardown is still in flight must NOT evict the session entry
            registry.forgetSession("sess-concurrent-fail");

            Future<TeardownReceipt> concurrentSession = pool.submit(() -> registry.teardownSession("sess-concurrent-fail", false));
            Future<List<TeardownReceipt>> concurrentAll = pool.submit(registry::teardownAll);

            assertThat(concurrentSession.isDone()).isFalse();
            assertThat(concurrentAll.isDone()).isFalse();

            finishRelease.countDown();

            TeardownReceipt primary = first.get(5, TimeUnit.SECONDS);
            TeardownReceipt joined = concurrentSession.get(5, TimeUnit.SECONDS);
            List<TeardownReceipt> allReceipts = concurrentAll.get(5, TimeUnit.SECONDS);

            assertThat(primary.status()).isEqualTo(TeardownStatus.FAILED);
            assertThat(primary.releaseSent()).isTrue();
            assertThat(primary.closedForwards()).isZero();
            assertThat(primary.incompleteForwards()).isEqualTo(1);
            assertThat(joined).isEqualTo(primary);
            assertThat(allReceipts).containsExactly(primary);
            assertThat(releaseCalls.get()).isEqualTo(1);
        }

        // Error thrown by a handle release propagates without hanging concurrent waiters
        CountDownLatch errorStarted = new CountDownLatch(1);
        CountDownLatch allowError = new CountDownLatch(1);
        registry.register("sess-concurrent-error", new ForwardHandle() {
            @Override
            public int localPort() {
                return 43202;
            }

            @Override
            public CleanupState release() {
                errorStarted.countDown();
                try {
                    assertThat(allowError.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                throw new AssertionError("simulated fatal handle release error");
            }
        });
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<TeardownReceipt> primaryError = pool.submit(() -> registry.teardownSession("sess-concurrent-error", false));
            assertThat(errorStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<TeardownReceipt> joinedError = pool.submit(() -> registry.teardownSession("sess-concurrent-error", false));
            allowError.countDown();

            assertThatThrownBy(() -> primaryError.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(AssertionError.class);
            assertThatThrownBy(() -> joinedError.get(5, TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(AssertionError.class);
        }

        // Multi-handle teardown where first handle throws Error still releases remaining handles and retains closed receipt
        AtomicInteger secondHandleReleases = new AtomicInteger();
        registry.register("sess-multi-error", new ForwardHandle() {
            @Override
            public int localPort() {
                return 43203;
            }

            @Override
            public CleanupState release() {
                throw new AssertionError("first handle fatal error");
            }
        });
        registry.register("sess-multi-error", handle(43204, CleanupState.COMPLETE, secondHandleReleases));
        assertThatThrownBy(() -> registry.teardownSession("sess-multi-error", true))
            .isInstanceOf(AssertionError.class)
            .hasMessageContaining("first handle fatal error");
        assertThat(secondHandleReleases.get()).isEqualTo(1);
        assertThat(registry.activeForwardCount("sess-multi-error")).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4377")
    @Test
    @DisplayName("teardownAll isolates per-session Error/RuntimeException, tears down remaining sessions, and attaches suppressed failures")
    void teardownAllIsolatesSessionErrorsAndSuppressesSecondaryFailures() {
        OwnedForwardRegistry registry = new OwnedForwardRegistry(classifier, fixedClock);
        AtomicInteger secondSessionReleases = new AtomicInteger();
        registry.register("sess-all-1", new ForwardHandle() {
            @Override
            public int localPort() {
                return 43301;
            }

            @Override
            public CleanupState release() {
                throw new AssertionError("first session fatal error");
            }
        });
        registry.register("sess-all-2", new ForwardHandle() {
            @Override
            public int localPort() {
                return 43302;
            }

            @Override
            public CleanupState release() {
                secondSessionReleases.incrementAndGet();
                throw new AssertionError("second session fatal error");
            }
        });
        AtomicInteger thirdSessionReleases = new AtomicInteger();
        registry.register("sess-all-3", handle(43303, CleanupState.COMPLETE, thirdSessionReleases));

        assertThatThrownBy(registry::teardownAll)
            .isInstanceOf(AssertionError.class)
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(AssertionError.class);
                String combined = ex.getMessage() + "|" + ex.getSuppressed()[0].getMessage();
                assertThat(combined).contains("first session fatal error").contains("second session fatal error");
            });
        assertThat(secondSessionReleases.get()).isEqualTo(1);
        assertThat(thirdSessionReleases.get()).isEqualTo(1);
        assertThat(registry.activeForwardCount("sess-all-1")).isZero();
        assertThat(registry.activeForwardCount("sess-all-2")).isZero();
        assertThat(registry.activeForwardCount("sess-all-3")).isZero();
    }

    private static void assertOpenAndTrackFails(
        OwnedForwardRegistry registry,
        String sessionId,
        RemoteForwarder forwarder,
        Instant deadline,
        DesktopErrorCode expectedCode
    ) {
        assertThatThrownBy(() -> {
            try (ForwardHandle handle = registry.openAndTrack(sessionId, forwarder, forwardRequest(), control(), deadline)) {
                throw new AssertionError("Expected openAndTrack() to fail with " + expectedCode + ", got port " + handle.localPort());
            }
        })
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(expectedCode));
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
