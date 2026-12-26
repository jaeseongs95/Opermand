package io.github.jaeseongs95.opermand.app.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class MaintenanceServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    private static final class MemoryMaintenanceStore implements MaintenanceStore {
        private Reservation current;

        @Override
        public boolean occupied() {
            return current != null;
        }

        @Override
        public Optional<Instant> reservedAt() {
            return Optional.ofNullable(current).map(Reservation::reservedAt);
        }

        @Override
        public Optional<Reservation> reservation() {
            return Optional.ofNullable(current);
        }

        @Override
        public void reserve(Instant at) {
            reserve(at, null);
        }

        @Override
        public void reserve(Instant at, String ownerId) {
            if (current != null) {
                throw new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE);
            }
            this.current = new Reservation(at, ownerId, null, null);
        }

        @Override
        public void saveBaseline(String ownerId, Instant capturedAt, String countsJson) {
            if (current == null || (current.ownerId() != null && !current.ownerId().equals(ownerId))) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.current = new Reservation(current.reservedAt(), current.ownerId(), capturedAt, countsJson);
        }

        @Override
        public void release() {
            if (current == null) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.current = null;
        }

        @Override
        public void release(String ownerId) {
            if (current == null || (current.ownerId() != null && !current.ownerId().equals(ownerId))) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.current = null;
        }
    }

    private static final class StubQueueView implements OperationQueueView {
        private final AtomicReference<StateCounts> counts = new AtomicReference<>(StateCounts.none());

        void setCounts(StateCounts next) {
            counts.set(next);
        }

        @Override
        public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int queuedLimit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StateCounts counts() {
            return counts.get();
        }

        @Override
        public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
            return List.of();
        }
    }

    private static StateCounts countsOf(OperationState state) {
        Map<OperationState, Integer> map = new EnumMap<>(OperationState.class);
        map.put(state, 1);
        return new StateCounts(map);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4042")
    @Test
    @DisplayName("Exercises MaintenanceService ownership, preservation capture/compare, active-work refusal, and guarded release")
    void exercisesFullMaintenanceLifecycleAndRefusals() {
        MemoryMaintenanceStore store = new MemoryMaintenanceStore();
        StubQueueView queue = new StubQueueView();
        assertThat(queue.countsForTarget(new io.github.jaeseongs95.opermand.domain.id.TargetId("default")))
            .isEqualTo(queue.counts());
        MaintenanceService service = new MaintenanceService(store, queue, CLOCK);

        assertThat(service.capabilities().ownership()).isEqualTo(MaintenanceService.OWNERSHIP);
        assertThat(service.status(null).status()).isEqualTo("idle");
        assertThat(service.status("   ").reserved()).isFalse();
        assertThat(service.status("x".repeat(129)).reserved()).isFalse();

        // Unreserved capture/compare/invalid owners refused
        assertThatThrownBy(() -> service.reserve(null)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        assertThatThrownBy(() -> service.reserve("   ")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        assertThatThrownBy(() -> service.reserve("o".repeat(129))).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        for (String hiddenOwner : List.of("\0alice\n", "alice" + (char) 0x3164, "alice\u202E", "alice\uD800")) {
            assertThatThrownBy(() -> service.reserve(hiddenOwner)).isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        }
        assertThatThrownBy(() -> service.capturePreservation("alice")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        assertThatThrownBy(() -> service.comparePreservation("alice", "bad-contract")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        assertThatThrownBy(() -> service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));

        // Reserve as alice -> status distinguishes owner vs non-owner
        assertThat(service.reserve("alice").reserved()).isTrue();
        assertThat(service.status("alice").status()).isEqualTo("reserved-by-owner");
        assertThat(service.status("bob").status()).isEqualTo("reserved");
        assertThat(service.status(null).status()).isEqualTo("reserved");
        assertThat(service.status("alice").reservedAt()).isEqualTo(T0.toEpochMilli());

        // Non-owner refused on capture/compare/release
        assertThatThrownBy(() -> service.capturePreservation("bob")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        assertThatThrownBy(() -> service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));

        // Active operations prevent preservation capture
        queue.setCounts(countsOf(OperationState.RUNNING));
        assertThatThrownBy(() -> service.capturePreservation("alice")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE));

        // Idle capture succeeds; drift breaks compare and compare-required release
        queue.setCounts(StateCounts.none());
        assertThat(service.capturePreservation("alice").captured()).isTrue();
        assertThat(service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT).matched()).isTrue();

        queue.setCounts(countsOf(OperationState.PENDING));
        assertThat(service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT).matched()).isFalse();
        assertThatThrownBy(() -> service.release("alice", false, MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        assertThatThrownBy(() -> service.release("alice", true, null))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE));

        // Return to baseline -> compare-required release succeeds
        queue.setCounts(StateCounts.none());
        MaintenanceService.ReleaseResult released = service.release("alice", true, MaintenanceService.BASELINE_PRESERVATION_CONTRACT);
        assertThat(released.released()).isTrue();
        assertThat(released.comparisonContract()).isEqualTo(MaintenanceService.BASELINE_PRESERVATION_CONTRACT);
        assertThat(service.status("alice").status()).isEqualTo("idle");

        // Null queueView fallback + plain release without compareRequired
        MaintenanceService nullQueueService = new MaintenanceService(store, null, CLOCK);
        nullQueueService.reserve("carol");
        assertThat(nullQueueService.capturePreservation("carol").captured()).isTrue();
        // Simulated restart with a new MaintenanceService instance retains persisted owner & baseline
        MaintenanceService restarted = new MaintenanceService(store, queue, CLOCK);
        assertThat(restarted.status("carol").status()).isEqualTo(MaintenanceState.RESERVED_BY_OWNER.wireValue());
        assertThat(restarted.status("dave").status()).isEqualTo(MaintenanceState.RESERVED.wireValue());
        assertThat(restarted.comparePreservation("carol", MaintenanceService.BASELINE_PRESERVATION_CONTRACT).matched()).isTrue();
        assertThatThrownBy(() -> restarted.release("dave", true, MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        MaintenanceService.ReleaseResult plainRelease = restarted.release("carol", false, null);
        assertThat(plainRelease.released()).isTrue();
        assertThat(plainRelease.comparisonContract()).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4043")
    @Test
    @DisplayName("Handles nullable reservation timestamps, missing baseline fields on compare/release, invalid release contracts, and malformed baseline JSON")
    void handlesNullableReservationFieldsInvalidReleaseContractsAndMalformedBaselinePayloads() {
        MemoryMaintenanceStore store = new MemoryMaintenanceStore();
        StubQueueView queue = new StubQueueView();
        MaintenanceService service = new MaintenanceService(store, queue, CLOCK);

        // Reservation with null reservedAt reports reserved=true and reservedAt=null
        store.current = new MaintenanceStore.Reservation(null, "alice", null, null);
        MaintenanceService.Status nullTimestampStatus = service.status("alice");
        assertThat(nullTimestampStatus.reserved()).isTrue();
        assertThat(nullTimestampStatus.status()).isEqualTo(MaintenanceState.RESERVED_BY_OWNER.wireValue());
        assertThat(nullTimestampStatus.reservedAt()).isNull();

        // Release with compareRequired=true rejects unknown contract and missing baselineCapturedAt
        assertThatThrownBy(() -> service.release("alice", true, "unsupported-contract"))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
        assertThatThrownBy(() -> service.release("alice", true, null))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));

        // Reservation with baselineCapturedAt present but baselineCountsJson null refuses both compare and compare-required release
        store.current = new MaintenanceStore.Reservation(T0, "alice", T0, null);
        assertThatThrownBy(() -> service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        assertThatThrownBy(() -> service.release("alice", true, MaintenanceService.BASELINE_PRESERVATION_CONTRACT))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));

        // encodeCounts/decodeCounts multi-entry round-trip, whitespace formatting, and fail-closed validation on malformed payloads
        Map<OperationState, Integer> multiMap = new EnumMap<>(OperationState.class);
        multiMap.put(OperationState.COMPLETED, 2);
        multiMap.put(OperationState.FAILED, 1);
        StateCounts multi = new StateCounts(multiMap);
        String encoded = service.encodeCounts(multi);
        assertThat(service.decodeCounts(encoded)).isEqualTo(multi);
        assertThat(service.decodeCounts(" { \"COMPLETED\" : 2 , \"FAILED\" : 1 } ")).isEqualTo(multi);
        assertThat(service.decodeCounts("  { }  ")).isEqualTo(StateCounts.none());

        for (String invalid : List.of(
            "   ",
            "not-braced",
            "{unclosed",
            "{NO_COLON}",
            "{:1}",
            "{a:1}",
            "{COMPLETED\":1}",
            "{\"COMPLETED:1}",
            "[]",
            "123",
            "\"COMPLETED\"",
            "null",
            "{\"UNKNOWN_STATE\":1}",
            "{\"COMPLETED\":\"1\"}",
            "{\"COMPLETED\":1.5}",
            "{\"COMPLETED\":true}",
            "{\"COMPLETED\":null}",
            "{\"COMPLETED\":-1}",
            "{\"COMPLETED\":999999999999}",
            "{\"COMPLETED\":1} trailing"
        )) {
            assertThatThrownBy(() -> service.decodeCounts(invalid))
                .as("payload '%s'", invalid)
                .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> service.decodeCounts(null))
            .isInstanceOf(IllegalStateException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4044")
    @Test
    @DisplayName("MaintenanceStore default methods delegate reservation/reserve/release and guard saveBaseline")
    void maintenanceStoreDefaultMethodsDelegateAndGuardBaseline() {
        List<String> calls = new java.util.ArrayList<>();
        MaintenanceStore minimal = new MaintenanceStore() {
            private Instant at;

            @Override
            public boolean occupied() {
                return at != null;
            }

            @Override
            public Optional<Instant> reservedAt() {
                return Optional.ofNullable(at);
            }

            @Override
            public void reserve(Instant reservedAt) {
                calls.add("reserve:" + reservedAt);
                this.at = reservedAt;
            }

            @Override
            public void release() {
                calls.add("release");
                this.at = null;
            }
        };

        assertThat(minimal.reservation()).isEmpty();
        minimal.reserve(T0, "owner-a");
        assertThat(minimal.occupied()).isTrue();
        assertThat(minimal.reservation()).contains(new MaintenanceStore.Reservation(T0, null, null, null));
        assertThatThrownBy(() -> minimal.saveBaseline("owner-a", T0, "{}"))
            .isInstanceOf(IllegalStateException.class);
        minimal.release("owner-a");
        assertThat(minimal.occupied()).isFalse();
        assertThat(calls).containsExactly("reserve:" + T0, "release");
    }
}
