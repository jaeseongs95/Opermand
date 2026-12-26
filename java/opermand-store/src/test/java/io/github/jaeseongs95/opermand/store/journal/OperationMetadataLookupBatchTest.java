package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OperationMetadataLookupBatchTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String DIGEST_HEX = "a".repeat(64);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4144")
    @Test
    @DisplayName("findByRequestKeys and findByIds chunk large inputs into bounded IN queries and short-circuit empty collections")
    void chunksLargeInputsAndShortCircuitsEmptyCollections() {
        OperationRowRepository repo = mock(OperationRowRepository.class);
        OperationMetadataLookup lookup = new OperationMetadataLookup(repo);

        assertThat(lookup.findByRequestKeys(List.of())).isEmpty();
        assertThat(lookup.findByIds(List.of())).isEmpty();
        verify(repo, never()).findByRequestKeyIn(anyCollection());
        verify(repo, never()).findAllById(any());

        int count = OperationMetadataLookup.BATCH_CHUNK_SIZE * 2 + 25;
        List<RequestKey> keys = new ArrayList<>(count);
        List<OperationId> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            keys.add(new RequestKey(String.format("batch-req-key-%06d", i)));
            ids.add(new OperationId(String.format("%048x", i + 1)));
        }

        when(repo.findByRequestKeyIn(anyCollection())).thenAnswer(inv -> {
            Collection<?> chunk = inv.getArgument(0);
            assertThat(chunk.size()).isLessThanOrEqualTo(OperationMetadataLookup.BATCH_CHUNK_SIZE);
            String first = chunk.iterator().next().toString();
            int idx = Integer.parseInt(first.substring("batch-req-key-".length()));
            return List.of(row(ids.get(idx).value(), first));
        });
        when(repo.findAllById(any())).thenAnswer(inv -> {
            Iterable<?> chunk = inv.getArgument(0);
            List<String> list = new ArrayList<>();
            chunk.forEach(item -> list.add(item.toString()));
            assertThat(list.size()).isLessThanOrEqualTo(OperationMetadataLookup.BATCH_CHUNK_SIZE);
            String firstId = list.getFirst();
            return List.of(row(firstId, "batch-req-key-999999"));
        });

        Map<RequestKey, OperationMetadataLookup.Entry> byKey = lookup.findByRequestKeys(keys);
        Map<OperationId, OperationMetadataLookup.Entry> byId = lookup.findByIds(ids);

        verify(repo, times(3)).findByRequestKeyIn(anyCollection());
        verify(repo, times(3)).findAllById(any());
        assertThat(byKey).hasSize(3);
        assertThat(byId).hasSize(3);
        assertThat(byKey.get(keys.getFirst()).contractDigest()).isEqualTo(new Digest(DIGEST_HEX));
    }

    private static OperationRow row(String id, String requestKey) {
        return new OperationRow(
            id, requestKey, "owner", "target-1", DIGEST_HEX,
            OperationKind.COMMAND, OperationState.COMPLETED, 1L,
            ApprovalMode.AUTOMATIC, "rw", DIGEST_HEX, DIGEST_HEX,
            null, null, NOW, NOW, null, NOW, NOW, NOW, null,
            OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, RecoveryReason.NONE, AuditState.NONE
        );
    }
}
