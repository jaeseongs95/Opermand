package io.github.jaeseongs95.opermand.migrate.target;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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

/**
 * Fast unit counterpart to {@code MigrateScaleTest}: verifies {@link HistoryWriter} imports more than 10,000 rows
 * with unlimited concurrency/budget settings and drops none.
 */
@VeridgerKind("UNIT")
class MigrateScaleUnitTest {

    private static final int DENIED = 10_000;
    private static final int COMPLETED = 50;

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4371")
    @Test
    @DisplayName("HistoryWriter imports 10,050 plans with unlimited limits without dropping or refusing any row")
    void historyWriterImportsBeyondLegacyCapWithoutLimits() {
        LegacyTranslator translator = new LegacyTranslator(JsonParserFactory.getJsonParser(), new Sha256Digester());
        long t0 = Instant.parse("2026-11-20T00:00:00Z").toEpochMilli();
        String rev = "a".repeat(64);
        CountingStore store = new CountingStore();
        HistoryWriter writer = new HistoryWriter(store);

        for (int n = 1; n <= DENIED; n++) {
            String id = String.format("%048x", n);
            String body = "{\"id\":\"" + id + "\",\"kind\":\"command\",\"state\":\"denied\""
                + ",\"createdAt\":" + t0 + ",\"startedAt\":null,\"finishedAt\":" + (t0 + 10)
                + ",\"targetId\":\"prod-web-1\",\"targetRevision\":\"" + rev + "\",\"profile\":\"ops\""
                + ",\"decision\":{\"decision\":\"deny\",\"reasonCode\":\"policy_denied\",\"policyRevision\":1}"
                + ",\"operation\":{\"command\":\"uname -a\"}}";
            ImportPlan plan = switch (translator.translate(
                new LegacyRow("operations.sqlite", id, String.format("req-scale-d-%06d", n), body, null))) {
                case Translation.Import imp -> imp.plan();
                case Translation.NotMigrated nm -> throw new AssertionError("Denied row not migrated: " + nm.kind() + " / " + nm.reason());
                case Translation.Rejected rej -> throw new AssertionError("Denied row rejected: " + rej.reason());
            };
            writer.write(plan);
        }
        for (int n = DENIED + 1; n <= DENIED + COMPLETED; n++) {
            String id = String.format("%048x", n);
            String body = "{\"id\":\"" + id + "\",\"kind\":\"command\",\"state\":\"completed\""
                + ",\"createdAt\":" + t0 + ",\"startedAt\":" + (t0 + 100) + ",\"finishedAt\":" + (t0 + 200)
                + ",\"targetId\":\"prod-web-1\",\"targetRevision\":\"" + rev + "\",\"profile\":\"ops\""
                + ",\"decision\":{\"decision\":\"execute\",\"reasonCode\":\"command_set\",\"policyRevision\":1}"
                + ",\"operation\":{\"command\":\"uname -a\"}"
                + ",\"result\":{\"execution\":{\"reason\":\"exit\",\"remoteState\":\"exited\",\"exitCode\":0,\"cleanupComplete\":true}}}";
            ImportPlan plan = switch (translator.translate(
                new LegacyRow("operations.sqlite", id, String.format("req-scale-c-%06d", n), body, null))) {
                case Translation.Import imp -> imp.plan();
                case Translation.NotMigrated nm -> throw new AssertionError("Completed row not migrated: " + nm.kind() + " / " + nm.reason());
                case Translation.Rejected rej -> throw new AssertionError("Completed row rejected: " + rej.reason());
            };
            writer.write(plan);
        }

        assertThat(store.accepted.get()).isEqualTo(DENIED + COMPLETED);
        assertThat(store.denied.get()).isEqualTo(DENIED);
        assertThat(store.completed.get()).isEqualTo(COMPLETED);
        assertThat(store.claimed.get()).isEqualTo(COMPLETED);
        assertThat(store.sawUnlimitedLimits).isTrue();
    }

    private static final class CountingStore implements HistoryWriter.StoreAdapter {
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger claimed = new AtomicInteger();
        final AtomicInteger denied = new AtomicInteger();
        final AtomicInteger completed = new AtomicInteger();
        boolean sawUnlimitedLimits;
        private Operation current;

        @Override
        public Operation accept(NewOperation spec, Admission admission, OperationId id, Instant at) {
            accepted.incrementAndGet();
            current = Operation.admit(spec, id, at, admission);
            if (current.state() == OperationState.DENIED) {
                denied.incrementAndGet();
            }
            return current;
        }

        @Override
        public Optional<Operation> claim(OperationId id, long expectedVersion, ConcurrencyLimits limits, Instant at) {
            claimed.incrementAndGet();
            sawUnlimitedLimits = limits.globalConcurrency().value() == Integer.MAX_VALUE
                && limits.targetConcurrency().value() == Integer.MAX_VALUE
                && limits.unknownBudgetLimit().value() == Integer.MAX_VALUE;
            current = current.claim(at);
            return Optional.of(current);
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            current = next;
            if (next.state() == OperationState.COMPLETED) {
                completed.incrementAndGet();
            }
            return next;
        }
    }
}
