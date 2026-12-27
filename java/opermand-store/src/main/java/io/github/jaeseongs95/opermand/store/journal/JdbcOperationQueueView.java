package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.FenceKey;
import io.github.jaeseongs95.opermand.domain.schedule.QueuedOperation;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * {@link OperationQueueView} over the journal tables: the counts and lists the scheduler's decision needs, read in one transaction and handed over as the domain's
 * {@code SchedulingView}. Nothing here decides; the decision is {@code OperationScheduler}'s.
 */
public class JdbcOperationQueueView implements OperationQueueView {

    private final OperationRowRepository operations;
    private final OperationStorage storage;
    private final Digester digester;
    private final JdbcClient jdbc;

    JdbcOperationQueueView(
        OperationRowRepository operations,
        OperationStorage storage,
        Digester digester,
        JdbcClient jdbc
    ) {
        this.operations = Objects.requireNonNull(operations, "operations");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int queuedLimit) {
        List<OperationRow> queuedRows = operations.findByStateOrderByReadySequenceAsc(OperationState.QUEUED, PageRequest.ofSize(queuedLimit));
        List<QueuedOperation> queued = new ArrayList<>();
        Set<String> targets = new LinkedHashSet<>();
        for (OperationRow row : queuedRows) {
            targets.add(row.targetId());
            Deadline expiry = row.expiresAt() == null ? new Deadline.None() : new Deadline.At(row.expiresAt());
            ConflictKey conflictKey = row.conflictKey() == null ? new ConflictKey.None() : new ConflictKey.Of(row.conflictKey());
            queued.add(new QueuedOperation(new OperationId(row.id()), row.version(), new TargetId(row.targetId()), TargetRevision.of(row.targetRevision()), conflictKey,
                expiry, row.readySequence()));
        }
        Map<TargetId, Integer> activeByTarget = new HashMap<>();
        Map<TargetId, Instant> lastStartedAt = new HashMap<>();
        Set<FenceKey> fenced = new HashSet<>();
        if (!targets.isEmpty()) {
            List<String> targetList = List.copyOf(targets);
            List<String> activeStateNames = OperationStorage.ACTIVE_STATES.stream().map(OperationState::name).toList();
            for (int start = 0; start < targetList.size(); start += 500) {
                List<String> slice = targetList.subList(start, Math.min(start + 500, targetList.size()));
                jdbc.sql("SELECT target_id, COUNT(*) AS cnt FROM operation WHERE target_id IN (:targets) AND state IN (:states) GROUP BY target_id")
                    .param("targets", slice)
                    .param("states", activeStateNames)
                    .query(rs -> {
                        activeByTarget.put(new TargetId(rs.getString("target_id")), Math.toIntExact(rs.getLong("cnt")));
                    });
                jdbc.sql("SELECT target_id, MAX(started_at) AS max_started_at FROM operation WHERE started_at IS NOT NULL AND target_id IN (:targets) GROUP BY target_id")
                    .param("targets", slice)
                    .query(rs -> {
                        LocalDateTime maxStarted = rs.getObject("max_started_at", LocalDateTime.class);
                        if (maxStarted != null) {
                            lastStartedAt.put(new TargetId(rs.getString("target_id")), maxStarted.toInstant(ZoneOffset.UTC));
                        }
                    });
            }
            Set<String> conflictHashes = new LinkedHashSet<>();
            for (QueuedOperation entry : queued) {
                if (entry.conflictKey() instanceof ConflictKey.Of(String value)) {
                    conflictHashes.add(digester.digestUtf8(value).hex());
                }
            }
            if (!conflictHashes.isEmpty()) {
                record HeldFence(String targetId, String revision, String hash) {
                }
                Set<HeldFence> heldFences = new HashSet<>();
                List<String> hashList = List.copyOf(conflictHashes);
                for (int tStart = 0; tStart < targetList.size(); tStart += 500) {
                    List<String> targetSlice = targetList.subList(tStart, Math.min(tStart + 500, targetList.size()));
                    for (int start = 0; start < hashList.size(); start += 500) {
                        List<String> slice = hashList.subList(start, Math.min(start + 500, hashList.size()));
                        jdbc.sql("SELECT target_id, target_revision, conflict_digest FROM operation_fence WHERE target_id IN (:targets) AND conflict_digest IN (:hashes)")
                            .param("targets", targetSlice)
                            .param("hashes", slice)
                            .query(rs -> {
                                heldFences.add(new HeldFence(rs.getString("target_id"), rs.getString("target_revision"), rs.getString("conflict_digest")));
                            });
                    }
                }
                for (QueuedOperation entry : queued) {
                    if (entry.conflictKey() instanceof ConflictKey.Of(String value)) {
                        String hash = digester.digestUtf8(value).hex();
                        if (heldFences.contains(new HeldFence(entry.targetId().value(), entry.targetRevision().hex(), hash))) {
                            fenced.add(new FenceKey(entry.targetId(), entry.targetRevision(), value));
                        }
                    }
                }
            }
        }
        int activeTotal = (int) operations.countByStateIn(OperationStorage.ACTIVE_STATES);
        return new SchedulingView(queued, activeTotal, activeByTarget, (int) operations.countLiveUnknown(), lastStartedAt, fenced, limits, now);
    }

    @Override
    public StateCounts counts() {
        return aggregateStateCounts(null);
    }

    @Override
    public StateCounts countsForTarget(TargetId targetId) {
        return aggregateStateCounts(targetId);
    }

    private StateCounts aggregateStateCounts(TargetId targetId) {
        String sql = targetId == null
            ? "SELECT state, COUNT(*) AS cnt FROM operation GROUP BY state"
            : "SELECT state, COUNT(*) AS cnt FROM operation WHERE target_id = :targetId GROUP BY state";
        var spec = jdbc.sql(sql);
        if (targetId != null) {
            spec = spec.param("targetId", targetId.value());
        }
        Map<OperationState, Integer> counts = new EnumMap<>(OperationState.class);
        spec.query(rs -> {
            OperationState state = OperationState.valueOf(rs.getString("state"));
            long count = rs.getLong("cnt");
            if (count > 0) {
                counts.put(state, Math.toIntExact(count));
            }
        });
        return new StateCounts(counts);
    }

    @Override
    public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
        return fetchInStates(states, filter, limit).get();
    }

    @Override
    public Supplier<List<Operation>> fetchInStates(Set<OperationState> states, TargetFilter filter, int limit) {
        Collection<OperationState> wanted = Set.copyOf(states);
        Pageable page = PageRequest.ofSize(limit);
        List<OperationRow> rows = switch (filter) {
            case TargetFilter.AnyTarget _ -> operations.findByStateInOrderByCreatedAtAscIdAsc(wanted, page);
            case TargetFilter.OnlyTarget only -> operations.findByTargetIdAndStateInOrderByCreatedAtAscIdAsc(only.targetId().value(), wanted, page);
        };
        List<OperationStorage.LoadedOperation> raw = storage.fetchRawBatch(rows);
        return () -> raw.stream().map(storage::hydrate).toList();
    }
}
