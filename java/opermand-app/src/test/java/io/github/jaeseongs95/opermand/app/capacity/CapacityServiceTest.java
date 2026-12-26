package io.github.jaeseongs95.opermand.app.capacity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CapacityServiceTest {

    private RuntimeCapacityStore store;
    private MaintenanceStore maintenance;
    private ConfiguredTargets targets;
    private CapacityService service;

    @BeforeEach
    void setUp() {
        store = mock(RuntimeCapacityStore.class);
        maintenance = mock(MaintenanceStore.class);
        targets = mock(ConfiguredTargets.class);
        when(maintenance.occupied()).thenReturn(false);
        when(targets.entries()).thenReturn(List.of());
        service = new CapacityService(store, maintenance, targets, () -> 4);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3955")
    @Test
    @DisplayName("current recovers from DuplicateKeyException by reading the winning row, or throws IllegalStateException if it vanished")
    void currentHandlesDuplicateKeyRaceAndMissingWinner() {
        CapacityState winner = new CapacityState(1L, new Capacity(100), new Capacity(4), List.of());
        when(store.read()).thenReturn(Optional.empty()).thenReturn(Optional.of(winner));
        when(store.initialize(any())).thenThrow(new DuplicateKeyException("race"));

        assertThat(service.current()).isSameAs(winner);

        when(store.read()).thenReturn(Optional.empty()).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.current())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("vanished");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3956")
    @Test
    @DisplayName("update initializes absent row before compareAndSet and translates DuplicateKeyException to CAPACITY_REVISION_CONFLICT")
    void updateInitializesAbsentRowAndHandlesDuplicateKeyConflict() {
        CapacityState proposed = new CapacityState(1L, new Capacity(200), new Capacity(8), List.of());
        CapacityState updated = new CapacityState(2L, new Capacity(200), new Capacity(8), List.of());

        when(store.read()).thenReturn(Optional.empty());
        when(store.initialize(any())).thenReturn(proposed);
        when(store.compareAndSet(eq(1L), eq(proposed))).thenReturn(updated);

        assertThat(service.update(1L, proposed)).isSameAs(updated);
        verify(store).initialize(any());

        when(store.initialize(any())).thenThrow(new DuplicateKeyException("dup"));
        assertThatThrownBy(() -> service.update(1L, proposed))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(CapacityErrorCode.CAPACITY_REVISION_CONFLICT);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3957")
    @Test
    @DisplayName("currentLimits merges live dynamic target capacities and updated runtime overrides")
    void currentLimitsReflectsRuntimeUpdatesAndDynamicTargetCapacities() {
        io.github.jaeseongs95.opermand.domain.id.TargetId dynId = new io.github.jaeseongs95.opermand.domain.id.TargetId("dyn01");
        io.github.jaeseongs95.opermand.domain.target.Target dynTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            dynId,
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Dynamic"),
            new io.github.jaeseongs95.opermand.domain.target.ProfileAlias("dyn_ro"),
            new io.github.jaeseongs95.opermand.domain.target.ProfileAlias("dyn_rw"),
            new io.github.jaeseongs95.opermand.domain.target.ProfileAlias("v1"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON,
            io.github.jaeseongs95.opermand.domain.target.TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Explicit(new Capacity(9)),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Explicit(new Capacity(3)),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop()
        );
        when(targets.entries()).thenReturn(List.of(dynTarget));
        when(store.read()).thenReturn(Optional.empty());
        assertThat(service.currentLimits().concurrencyOf(dynId)).isEqualTo(new Capacity(3));
        assertThat(service.currentLimits().queueCapacityOf(dynId)).isEqualTo(new Capacity(9));

        CapacityState next = new CapacityState(2L, new Capacity(120), new Capacity(12), List.of(
            new CapacityState.TargetCapacity(
                dynId,
                new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Explicit(new Capacity(40)),
                new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited()
            )
        ));
        CapacityState current = new CapacityState(1L, new Capacity(40), new Capacity(4), List.of());
        when(store.read()).thenReturn(Optional.of(current));
        when(store.compareAndSet(eq(1L), eq(next))).thenReturn(next);
        service.update(1L, next);

        assertThat(service.currentLimits().globalConcurrency()).isEqualTo(new Capacity(12));
        assertThat(service.currentLimits().queueCapacity()).isEqualTo(new Capacity(120));
        assertThat(service.currentLimits().queueCapacityOf(dynId)).isEqualTo(new Capacity(40));
        assertThat(service.currentLimits().concurrencyOf(dynId)).isEqualTo(new Capacity(1));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3958")
    @Test
    @DisplayName("currentLimits caches uninitialized empty runtime state so repeated lookups query the store at most once")
    void currentLimitsCachesAbsentRuntimeStateWithoutRepeatedReads() {
        when(store.read()).thenReturn(Optional.empty());

        for (int i = 0; i < 5; i++) {
            assertThat(service.currentLimits().globalConcurrency()).isNotNull();
        }
        verify(store, times(1)).read();

        // Startup run() on an empty table also populates the absent-state cache so subsequent currentLimits() never re-query
        RuntimeCapacityStore startupStore = mock(RuntimeCapacityStore.class);
        when(startupStore.read()).thenReturn(Optional.empty());
        CapacityService startupService = new CapacityService(startupStore, maintenance, targets, () -> 4);
        startupService.run();
        for (int i = 0; i < 5; i++) {
            assertThat(startupService.currentLimits().globalConcurrency()).isNotNull();
        }
        verify(startupStore, times(1)).read();

        // Initializing via current() refreshes the cached state coherently for subsequent currentLimits() calls
        CapacityState created = new CapacityState(1L, new Capacity(150), new Capacity(6), List.of());
        when(startupStore.initialize(any())).thenReturn(created);
        assertThat(startupService.current()).isSameAs(created);
        verify(startupStore, times(2)).read();

        assertThat(startupService.currentLimits().queueCapacity()).isEqualTo(new Capacity(150));
        assertThat(startupService.currentLimits().globalConcurrency()).isEqualTo(new Capacity(6));
        verify(startupStore, times(2)).read();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3959")
    @Test
    @DisplayName("cached runtime state advances monotonically so a stale concurrent read or empty reload never regresses a newer update")
    void cachedRuntimeStateNeverRegressesOnConcurrentReadAndUpdate() throws Exception {
        CapacityState v1 = new CapacityState(1L, new Capacity(100), new Capacity(10), List.of());
        CapacityState v2 = new CapacityState(2L, new Capacity(20), new Capacity(2), List.of());

        CountDownLatch staleReadEntered = new CountDownLatch(1);
        CountDownLatch allowStaleReadReturn = new CountDownLatch(1);
        AtomicInteger readCount = new AtomicInteger();

        when(store.read()).thenAnswer(inv -> {
            int n = readCount.incrementAndGet();
            if (n == 1) {
                staleReadEntered.countDown();
                assertThat(allowStaleReadReturn.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.of(v1);
            }
            return Optional.of(v1);
        });
        when(store.compareAndSet(eq(1L), eq(v2))).thenReturn(v2);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<CapacityState> staleReader = pool.submit(() -> service.current());
            assertThat(staleReadEntered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(service.update(1L, v2)).isSameAs(v2);
            assertThat(service.currentLimits().globalConcurrency()).isEqualTo(new Capacity(2));
            assertThat(service.currentLimits().queueCapacity()).isEqualTo(new Capacity(20));

            allowStaleReadReturn.countDown();
            assertThat(staleReader.get(5, TimeUnit.SECONDS)).isSameAs(v1);
        }

        // Stale v1 read finishing after v2 commit must not overwrite cached v2 limits
        assertThat(service.currentLimits().globalConcurrency()).isEqualTo(new Capacity(2));
        assertThat(service.currentLimits().queueCapacity()).isEqualTo(new Capacity(20));

        // Empty startup read must likewise never regress a cached non-empty state
        when(store.read()).thenReturn(Optional.empty());
        service.run();
        assertThat(service.currentLimits().globalConcurrency()).isEqualTo(new Capacity(2));
        assertThat(service.currentLimits().queueCapacity()).isEqualTo(new Capacity(20));
    }
}
