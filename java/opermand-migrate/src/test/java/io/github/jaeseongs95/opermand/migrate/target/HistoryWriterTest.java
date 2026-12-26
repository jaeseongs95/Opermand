package io.github.jaeseongs95.opermand.migrate.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonParserFactory;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.migrate.plan.ImportPlan;
import io.github.jaeseongs95.opermand.migrate.plan.LegacyTranslator;
import io.github.jaeseongs95.opermand.migrate.plan.Translation;
import io.github.jaeseongs95.opermand.migrate.source.LegacyRow;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class HistoryWriterTest {

    private static ImportPlan completedPlan(String id) {
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
        long t0 = Instant.parse("2026-11-20T00:00:00Z").toEpochMilli();
        String body = "{\"id\":\"" + id + "\",\"kind\":\"command\",\"state\":\"completed\""
            + ",\"createdAt\":" + t0 + ",\"startedAt\":" + (t0 + 100) + ",\"finishedAt\":" + (t0 + 200)
            + ",\"targetId\":\"prod-web-1\",\"targetRevision\":\"" + "a".repeat(64) + "\",\"profile\":\"ops\""
            + ",\"decision\":{\"decision\":\"approval_required\"},\"operation\":{\"command\":\"uname -a\"}"
            + ",\"result\":{\"execution\":{\"reason\":\"exit\",\"remoteState\":\"exited\",\"exitCode\":0,\"cleanupComplete\":true}}}";
        Translation translated = translator.translate(new LegacyRow("operations.sqlite", id, "req-key-0123456789-" + id, body, null));
        return ((Translation.Import) translated).plan();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3600")
    @Test
    @DisplayName("HistoryWriter threads returned Operation through accept, claim, and save with zero re-fetch lookups")
    void writeThreadsReturnedOperationWithoutRefetching() {
        ImportPlan plan = completedPlan(String.format("%048x", 1));
        RecordingStore store = new RecordingStore(false);

        new HistoryWriter(store).write(plan);

        assertThat(store.acceptCalls.get()).isEqualTo(1);
        assertThat(store.claimCalls.get()).isEqualTo(1);
        assertThat(store.saveCalls.get()).isEqualTo(plan.steps().size() - 1);
        assertThat(store.latest).isNotNull();
        assertThat(store.latest.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(store.latest.version()).isEqualTo(1L + plan.steps().size());
        assertThat(store.savedExpectedVersions).isSorted();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3601")
    @Test
    @DisplayName("HistoryWriter throws IllegalStateException when claim refuses an operation")
    void writeThrowsWhenClaimDoesNotSucceed() {
        ImportPlan plan = completedPlan(String.format("%048x", 2));
        RecordingStore refusingStore = new RecordingStore(true);

        assertThatThrownBy(() -> new HistoryWriter(refusingStore).write(plan))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(plan.id().value());
        assertThat(refusingStore.acceptCalls.get()).isEqualTo(1);
        assertThat(refusingStore.claimCalls.get()).isEqualTo(1);
        assertThat(refusingStore.saveCalls.get()).isEqualTo(1);
    }

    private static final class RecordingStore implements HistoryWriter.StoreAdapter {
        private final boolean refuseClaim;
        final AtomicInteger acceptCalls = new AtomicInteger();
        final AtomicInteger claimCalls = new AtomicInteger();
        final AtomicInteger saveCalls = new AtomicInteger();
        final List<Long> savedExpectedVersions = new ArrayList<>();
        Operation latest;

        RecordingStore(boolean refuseClaim) {
            this.refuseClaim = refuseClaim;
        }

        @Override
        public Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at) {
            acceptCalls.incrementAndGet();
            latest = Operation.admit(spec, id, at, admission);
            return latest;
        }

        @Override
        public Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at) {
            claimCalls.incrementAndGet();
            assertThat(expectedVersion).isEqualTo(latest.version());
            if (refuseClaim) {
                return Optional.empty();
            }
            Operation claimed = latest.claim(at);
            latest = claimed;
            return Optional.of(claimed);
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            saveCalls.incrementAndGet();
            assertThat(expectedVersion).isEqualTo(latest.version());
            savedExpectedVersions.add(expectedVersion);
            latest = next;
            return next;
        }
    }
}
