package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.FenceKey;
import io.github.jaeseongs95.opermand.domain.schedule.QueuedOperation;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
@JournalTest
class JdbcOperationQueueViewTest {

    private static final ConcurrencyLimits LIMITS = ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(10)).withTargetConcurrency(new Capacity(10));

    private final JdbcOperationJournal journal;
    private final JdbcClaimStore claims;
    private final JdbcOperationQueueView view;
    private final JdbcTemplate jdbc;
    private final JournalFixture fx = new JournalFixture();

    JdbcOperationQueueViewTest(JdbcOperationJournal journal, JdbcClaimStore claims, JdbcOperationQueueView view, JdbcTemplate jdbc) {
        this.journal = journal;
        this.claims = claims;
        this.view = view;
        this.jdbc = jdbc;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0690")
    @Test
    @DisplayName("S2-SC-01 input: the scheduling view lists the queued operations in ready order with their positions, and counts what is active")
    void theViewListsTheQueueInReadyOrder() {
        Operation first = fx.queued(journal, fx.command("first", "alpha", "echo", new ConflictKey.None()));
        Operation second = fx.queued(journal, fx.command("second", "beta", "echo", new ConflictKey.None()));
        Operation third = fx.queued(journal, fx.command("third", "alpha", "echo", new ConflictKey.None()));
        ClaimResult started = claims.claim(first.id(), first.version(), LIMITS, JournalFixture.NOW.plusSeconds(5));
        assertThat(started).isInstanceOf(ClaimResult.Claimed.class);

        SchedulingView snapshot = view.schedulingView(LIMITS, JournalFixture.NOW.plusSeconds(6), 10);

        assertThat(snapshot.queued().stream().map(QueuedOperation::id)).containsExactly(second.id(), third.id());
        assertThat(snapshot.queued().get(0).readySequence()).isLessThan(snapshot.queued().get(1).readySequence());
        assertThat(snapshot.activeTotal()).isEqualTo(1);
        assertThat(snapshot.activeOn(new TargetId("alpha"))).isEqualTo(1);
        assertThat(snapshot.activeOn(new TargetId("beta"))).isZero();
        assertThat(snapshot.lastStartedAt()).containsEntry(new TargetId("alpha"), JournalFixture.NOW.plusSeconds(5));
        assertThat(snapshot.lastStartedAt()).doesNotContainKey(new TargetId("beta"));
        assertThat(snapshot.liveUnknown()).isZero();
        assertThat(snapshot.limits()).isEqualTo(LIMITS);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0691")
    @Test
    @DisplayName("S2-SC-02 input: the view reports the conflict keys of queued operations that a live operation holds, and no others")
    void theViewReportsHeldConflictKeys() {
        Operation holder = fx.queued(journal, fx.command("holder", "alpha", "echo", new ConflictKey.Of("installer")));
        fx.queued(journal, fx.command("waiting", "alpha", "echo", new ConflictKey.Of("installer")));
        fx.queued(journal, fx.command("free", "alpha", "echo", new ConflictKey.Of("other")));
        claims.claim(holder.id(), holder.version(), LIMITS, JournalFixture.NOW.plusSeconds(5));

        SchedulingView snapshot = view.schedulingView(LIMITS, JournalFixture.NOW.plusSeconds(6), 10);

        assertThat(snapshot.fenced()).containsExactly(new FenceKey(new TargetId("alpha"), TargetRevision.of(JournalFixture.REVISION), "installer"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0692")
    @Test
    @DisplayName("the queue limit of the view cuts the list in ready order")
    void theViewCutsTheQueue() {
        for (int number = 0; number < 4; number++) {
            fx.queued(journal, fx.command("q" + number, "alpha", "echo " + number, new ConflictKey.None()));
        }
        assertThat(view.schedulingView(LIMITS, JournalFixture.NOW, 2).queued()).hasSize(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0693")
    @Test
    @DisplayName("the counts of the states and the list of the operations of a state and a target")
    void countsAndLists() {
        fx.pending(journal, fx.command("pending", "alpha", "echo", new ConflictKey.None()));
        Operation queuedAlpha = fx.queued(journal, fx.command("qa", "alpha", "echo", new ConflictKey.None()));
        Operation queuedBeta = fx.queued(journal, fx.command("qb", "beta", "echo", new ConflictKey.None()));

        StateCounts counts = view.counts();
        assertThat(counts.of(OperationState.PENDING)).isEqualTo(1);
        assertThat(counts.of(OperationState.QUEUED)).isEqualTo(2);
        assertThat(counts.of(OperationState.RUNNING)).isZero();

        assertThat(view.inStates(Set.of(OperationState.QUEUED), new TargetFilter.AnyTarget(), 10).stream().map(Operation::id)).containsExactlyInAnyOrder(queuedAlpha.id(), queuedBeta.id());
        assertThat(view.inStates(Set.of(OperationState.QUEUED), new TargetFilter.OnlyTarget(new TargetId("beta")), 10).stream().map(Operation::id)).containsExactly(queuedBeta.id());
        assertThat(view.inStates(Set.of(OperationState.QUEUED, OperationState.PENDING), new TargetFilter.AnyTarget(), 2)).hasSize(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0694")
    @Test
    @DisplayName("counts and countsForTarget aggregate all rows in SQL without a 500-row limit")
    void countsForTargetAggregatesBeyondFiveHundredRows() {
        String insertSql = "INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, "
            + "contract_digest, created_at, updated_at, ready_sequence, recovery_reason, audit_failure, outcome_certainty, reconciliation) "
            + "VALUES (?, ?, 'owner', ?, ?, 'COMMAND', ?, 1, 'OWNER', 'default', ?, ?, ?, ?, 'NONE', 'NONE', 'EXITED', 'NOT_REQUIRED')";
        Timestamp stamp = Timestamp.valueOf(LocalDateTime.ofInstant(JournalFixture.NOW, ZoneOffset.UTC));
        String hex = JournalFixture.REVISION;
        List<Object[]> batch = new ArrayList<>(535);
        for (int i = 0; i < 520; i++) {
            batch.add(new Object[] {
                String.format("%048x", 0x10000 + i),
                "bulk-a-" + String.format("%06d", i),
                "alpha",
                hex,
                "QUEUED",
                hex,
                stamp,
                stamp,
                (long) (i + 1)
            });
        }
        for (int i = 0; i < 15; i++) {
            batch.add(new Object[] {
                String.format("%048x", 0x20000 + i),
                "bulk-b-" + String.format("%06d", i),
                "beta",
                hex,
                "PENDING",
                hex,
                stamp,
                stamp,
                null
            });
        }
        jdbc.batchUpdate(insertSql, batch);

        StateCounts all = view.counts();
        assertThat(all.of(OperationState.QUEUED)).isEqualTo(520);
        assertThat(all.of(OperationState.PENDING)).isEqualTo(15);

        StateCounts alpha = view.countsForTarget(new TargetId("alpha"));
        assertThat(alpha.of(OperationState.QUEUED)).isEqualTo(520);
        assertThat(alpha.of(OperationState.PENDING)).isZero();

        StateCounts beta = view.countsForTarget(new TargetId("beta"));
        assertThat(beta.of(OperationState.PENDING)).isEqualTo(15);
        assertThat(beta.of(OperationState.QUEUED)).isZero();
    }
}
