package io.github.jaeseongs95.opermand.app.capacity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import io.github.jaeseongs95.opermand.app.config.AvailableCpus;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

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
}
