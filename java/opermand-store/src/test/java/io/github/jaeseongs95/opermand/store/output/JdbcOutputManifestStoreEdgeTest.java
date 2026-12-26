package io.github.jaeseongs95.opermand.store.output;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.output.OutputBinding;
import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.app.output.OutputTarget;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRowRepository;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Focused unit tests for boundary validation, unmeasured charges, version conflicts, and missing-budget errors
 * in {@link JdbcOutputManifestStore}.
 */
@VeridgerKind("UNIT")
class JdbcOutputManifestStoreEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final OutputId OUT_ID = new OutputId("a".repeat(48));
    private static final OperationId OP_ID = new OperationId("b".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4149")
    @Test
    @DisplayName("Validates negative expectedBytes/sizeBytes, unmeasured unavailable charges, idempotent unavailable calls, version conflicts, and missing budget rows")
    void validatesOutputManifestStoreEdgeCases() {
        CommandOutputRowRepository outputs = Mockito.mock(CommandOutputRowRepository.class);
        CommandOutputFormatRowRepository formats = Mockito.mock(CommandOutputFormatRowRepository.class);
        CommandOutputPageRowRepository pages = Mockito.mock(CommandOutputPageRowRepository.class);
        StorageBudgetRowRepository budgets = Mockito.mock(StorageBudgetRowRepository.class);
        JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        OutputLimits limits = new OutputLimits(Duration.ofMinutes(10), 1000L, 2000L, 2, 0L);

        JdbcOutputManifestStore store = new JdbcOutputManifestStore(outputs, formats, pages, budgets, aggregates,
                new OutputMapper(), new io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator(new java.util.Random(1L)), limits, Clock.fixed(T0, ZoneOffset.UTC));
        OutputBinding binding = new OutputBinding(OP_ID, new OutputTarget.Unbound());

        // Negative expectedBytes and sizeBytes
        assertThatThrownBy(() -> store.reserve(binding, -1L, T0, new DiskSpace(10_000L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.markReady(OUT_ID, new OutputFormats(Map.of()), -1L))
                .isInstanceOf(IllegalArgumentException.class);

        // markUnavailable with Unmeasured retained bytes raises charge to max(chargeBytes, maxOutputBytes)
        Mockito.when(budgets.adjust(Mockito.eq(StorageBudgetRowRepository.OUTPUT_SCOPE), Mockito.anyLong(), Mockito.anyLong())).thenReturn(1);
        CommandOutputRow pendingRow = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.PENDING,
                T1, null, 400L, StreamState.NONE, null, null, null, null, null, null, 1L);
        Mockito.when(outputs.findById(OUT_ID.value())).thenReturn(Optional.of(pendingRow));
        Mockito.when(outputs.bumpVersion(OUT_ID.value(), 1L, 2L)).thenReturn(1);

        store.markUnavailable(OUT_ID, T1, new RetainedBytes.Unmeasured());
        Mockito.verify(budgets).adjust(StorageBudgetRowRepository.OUTPUT_SCOPE, 600L, 0L);

        // markUnavailable when already UNAVAILABLE with identical expiresAt and charge is a no-op
        CommandOutputRow unavailRow = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.UNAVAILABLE,
                T1, null, 1000L, StreamState.NONE, null, null, null, null, null, null, 2L);
        Mockito.when(outputs.findById(OUT_ID.value())).thenReturn(Optional.of(unavailRow));
        store.markUnavailable(OUT_ID, T1, new RetainedBytes.Unmeasured());
        Mockito.verify(outputs, Mockito.never()).bumpVersion(OUT_ID.value(), 2L, 3L);

        // markUnavailable with same charge (delta == 0) but different expiry updates without budget adjust delta
        Instant t2 = T1.plusSeconds(60);
        Mockito.when(outputs.bumpVersion(OUT_ID.value(), 2L, 3L)).thenReturn(1);
        store.markUnavailable(OUT_ID, t2, new RetainedBytes.Measured(1000L));
        Mockito.verify(outputs).bumpVersion(OUT_ID.value(), 2L, 3L);

        // claimVersion conflict throws OUTPUT_VERSION_CONFLICT
        Mockito.when(outputs.bumpVersion(OUT_ID.value(), 2L, 3L)).thenReturn(0);
        assertThatThrownBy(() -> store.markUnavailable(OUT_ID, t2, new RetainedBytes.Measured(500L)))
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OUTPUT_VERSION_CONFLICT));

        // delete when concurrent delete already removed the row (removeById == 0) does not double-credit budget
        Mockito.reset(budgets);
        Mockito.when(budgets.adjust(StorageBudgetRowRepository.OUTPUT_SCOPE, 0L, 0L)).thenReturn(1);
        Mockito.when(outputs.removeById(OUT_ID.value())).thenReturn(0);
        store.delete(OUT_ID);
        Mockito.verify(budgets, Mockito.never()).adjust(StorageBudgetRowRepository.OUTPUT_SCOPE, -1000L, -1L);

        // Missing OUTPUT storage_budget row on reconcileBudget and lockBudget
        Mockito.when(budgets.reconcileOutput()).thenReturn(0);
        assertThatThrownBy(store::reconcileBudget).isInstanceOf(IllegalStateException.class);
        Mockito.when(budgets.adjust(StorageBudgetRowRepository.OUTPUT_SCOPE, 0L, 0L)).thenReturn(0);
        assertThatThrownBy(() -> store.delete(OUT_ID)).isInstanceOf(IllegalStateException.class);
    }
}
