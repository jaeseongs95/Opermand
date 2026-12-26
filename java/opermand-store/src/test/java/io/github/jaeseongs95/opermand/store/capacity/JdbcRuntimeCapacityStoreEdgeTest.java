package io.github.jaeseongs95.opermand.store.capacity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.relational.core.conversion.DbAction;
import org.springframework.data.relational.core.conversion.DbActionExecutionException;

import io.github.jaeseongs95.opermand.app.capacity.CapacityState;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Edge-case unit tests for {@link JdbcRuntimeCapacityStore} optimistic-lock conflict translation.
 */
@VeridgerKind("UNIT")
class JdbcRuntimeCapacityStoreEdgeTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4136")
    @Test
    @DisplayName("Refuses non-positive expectedVersion and distinguishes optimistic-locking DbActionExecutionException from other database failures")
    void translatesVersionAndDbActionExecutionExceptions() {
        RuntimeCapacityRowRepository capacities = Mockito.mock(RuntimeCapacityRowRepository.class);
        RuntimeCapacityTargetRowRepository targets = Mockito.mock(RuntimeCapacityTargetRowRepository.class);
        JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        JdbcRuntimeCapacityStore store = new JdbcRuntimeCapacityStore(capacities, targets, aggregates, new CapacityMapper());
        CapacityState state = new CapacityState(1L, new Capacity(10), new Capacity(4), List.of());

        assertThatThrownBy(() -> store.compareAndSet(0L, state))
                .isInstanceOfSatisfying(RequestRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.CAPACITY_REVISION_CONFLICT));

        DbAction<?> action = Mockito.mock(DbAction.class);
        DbActionExecutionException wrappedLock = new DbActionExecutionException(action, new OptimisticLockingFailureException("stale"));
        Mockito.doThrow(wrappedLock).when(capacities).save(Mockito.any());
        assertThatThrownBy(() -> store.compareAndSet(1L, state))
                .isInstanceOfSatisfying(RequestRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.CAPACITY_REVISION_CONFLICT));

        DbActionExecutionException wrappedOther = new DbActionExecutionException(action, new IllegalStateException("other db error"));
        Mockito.doThrow(wrappedOther).when(capacities).save(Mockito.any());
        assertThatThrownBy(() -> store.compareAndSet(1L, state))
                .isSameAs(wrappedOther);
    }
}
