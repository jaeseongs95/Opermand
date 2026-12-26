package io.github.jaeseongs95.opermand.app.output;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OutputManifestStoreTest {

    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4062")
    @Test
    @DisplayName("Default knownIds returns only non-missing candidates, forwards now, and returns an unmodifiable set")
    void defaultKnownIdsFiltersMissingAndHandlesEmptyCandidates() {
        OutputId readyId = id(1);
        OutputId pendingId = id(2);
        OutputId unavailableId = id(3);
        OutputId expiredId = id(4);
        OutputId missingId = id(5);

        OutputManifest readyManifest = new OutputManifest(
            readyId,
            new OutputBinding(new OperationId("a".repeat(48)), new OutputTarget.Unbound()),
            OutputState.READY,
            NOW.plusSeconds(60),
            10L,
            10L,
            new OutputFormats(Map.of()),
            new StreamInfo.NoStream(),
            1L
        );

        Map<OutputId, OutputLookup> lookups = Map.of(
            readyId, new OutputLookup.Ready(readyManifest),
            pendingId, new OutputLookup.Pending(),
            unavailableId, new OutputLookup.Unavailable(),
            expiredId, new OutputLookup.Expired()
        );
        List<Instant> observedNow = new ArrayList<>();

        OutputManifestStore store = new OutputManifestStore() {
            @Override
            public OutputLookup find(OutputId id, Instant now) {
                observedNow.add(now);
                return lookups.getOrDefault(id, new OutputLookup.Missing());
            }

            @Override
            public OutputReservation reserve(OutputBinding binding, long expectedBytes, Instant at, DiskSpace disk) {
                throw new UnsupportedOperationException();
            }

            @Override
            public OutputManifest recordStream(OutputId id, StreamInfo stream) {
                throw new UnsupportedOperationException();
            }

            @Override
            public OutputManifest markReady(OutputId id, OutputFormats formats, long sizeBytes) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void markUnavailable(OutputId id, Instant expiresAt, RetainedBytes retained) {
                throw new UnsupportedOperationException();
            }

            @Override
            public OutputBudget budget() {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<OutputManifest> expired(Instant now) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<OutputManifest> inState(OutputState state) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void delete(OutputId id) {
                throw new UnsupportedOperationException();
            }
        };

        assertThat(store.knownIds(List.of(), NOW)).isEmpty();
        assertThat(observedNow).isEmpty();

        Set<OutputId> known = store.knownIds(List.of(readyId, pendingId, unavailableId, expiredId, missingId), NOW);
        assertThat(known).containsExactlyInAnyOrder(readyId, pendingId, unavailableId, expiredId);
        assertThat(observedNow).hasSize(5).containsOnly(NOW);
        assertThatThrownBy(() -> known.add(missingId)).isInstanceOf(UnsupportedOperationException.class);

        assertThat(store.findByOperation(new OperationId("b".repeat(48)))).isEmpty();
        store.reconcileBudget();
    }

    private static OutputId id(int number) {
        return new OutputId(String.format("%048x", number));
    }
}
