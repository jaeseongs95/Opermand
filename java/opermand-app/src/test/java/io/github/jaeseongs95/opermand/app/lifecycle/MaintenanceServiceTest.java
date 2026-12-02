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

class MaintenanceServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    private static final class MemoryMaintenanceStore implements MaintenanceStore {
        private Instant reservedAt;

        @Override
        public boolean occupied() {
            return reservedAt != null;
        }

        @Override
        public Optional<Instant> reservedAt() {
            return Optional.ofNullable(reservedAt);
        }

        @Override
        public void reserve(Instant at) {
            if (reservedAt != null) {
                throw new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE);
            }
            this.reservedAt = at;
        }

        @Override
        public void release() {
            if (reservedAt == null) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.reservedAt = null;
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

    private static StateCounts countsOf(OperationState state, int count) {
        Map<OperationState, Integer> map = new EnumMap<>(OperationState.class);
        map.put(state, count);
        return new StateCounts(map);
    }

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
        queue.setCounts(countsOf(OperationState.RUNNING, 1));
        assertThatThrownBy(() -> service.capturePreservation("alice")).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE));

        // Idle capture succeeds; drift breaks compare and compare-required release
        queue.setCounts(StateCounts.none());
        assertThat(service.capturePreservation("alice").captured()).isTrue();
        assertThat(service.comparePreservation("alice", MaintenanceService.BASELINE_PRESERVATION_CONTRACT).matched()).isTrue();

        queue.setCounts(countsOf(OperationState.PENDING, 1));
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
        MaintenanceService nullQueueService = new MaintenanceService(store, (OperationQueueView) null, CLOCK);
        nullQueueService.reserve("carol");
        assertThat(nullQueueService.capturePreservation("carol").captured()).isTrue();
        assertThat(nullQueueService.comparePreservation("carol", MaintenanceService.BASELINE_PRESERVATION_CONTRACT).matched()).isTrue();
        MaintenanceService.ReleaseResult plainRelease = nullQueueService.release("carol", false, null);
        assertThat(plainRelease.released()).isTrue();
        assertThat(plainRelease.comparisonContract()).isNull();
    }
}
