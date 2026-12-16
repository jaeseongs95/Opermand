package io.github.jaeseongs95.opermand.app.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Use cases over {@link MaintenanceStore} for the admin {@code /api/maintenance/*} lifecycle endpoints
 * (ownership {@code durable-v1}, preservation baseline capture & comparison, Principles 4.4).
 */
@Service
public class MaintenanceService {

    public static final String OWNERSHIP = "durable-v1";
    public static final String BASELINE_PRESERVATION_CONTRACT = "durable-v1";

    private final MaintenanceStore store;
    private final ObjectProvider<OperationQueueView> queueViewProvider;
    private final Clock clock;
    private final JsonMapper jsonMapper;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;

    @Autowired
    public MaintenanceService(MaintenanceStore store, ObjectProvider<OperationQueueView> queueViewProvider, Clock clock,
                              JsonMapper jsonMapper, PlatformTransactionManager transactionManager) {
        this(store, queueViewProvider, clock, jsonMapper, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public MaintenanceService(MaintenanceStore store, OperationQueueView queueView, Clock clock) {
        this(store, queueView, clock, JsonMapper.shared());
    }

    public MaintenanceService(MaintenanceStore store, OperationQueueView queueView, Clock clock, JsonMapper jsonMapper) {
        this(store, fixedProvider(queueView), clock, jsonMapper, TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private MaintenanceService(MaintenanceStore store, ObjectProvider<OperationQueueView> queueViewProvider, Clock clock,
                               JsonMapper jsonMapper, TransactionOperations readTx, TransactionOperations writeTx) {
        this.store = Objects.requireNonNull(store, "store");
        this.queueViewProvider = Objects.requireNonNull(queueViewProvider, "queueViewProvider");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    private static <T> ObjectProvider<T> fixedProvider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getIfAvailable() {
                return value;
            }
        };
    }

    public Capabilities capabilities() {
        return new Capabilities(OWNERSHIP, BASELINE_PRESERVATION_CONTRACT);
    }

    public Status status(String owner) {
        String normalizedOwner = normalizeOptionalOwner(owner);
        MaintenanceStore.Reservation row = readTx.execute(tx -> store.reservation().orElse(null));
        if (row == null) {
            return new Status(MaintenanceState.IDLE.wireValue(), false, null, null, OWNERSHIP);
        }
        String holder = row.ownerId();
        MaintenanceState state = (normalizedOwner != null && normalizedOwner.equals(holder))
            ? MaintenanceState.RESERVED_BY_OWNER
            : MaintenanceState.RESERVED;
        return new Status(state.wireValue(), true, row.reservedAt() != null ? row.reservedAt().toEpochMilli() : null, holder, OWNERSHIP);
    }

    public ReserveResult reserve(String owner) {
        String validOwner = requireOwner(owner);
        Instant now = clock.instant();
        writeTx.executeWithoutResult(tx -> store.reserve(now, validOwner));
        return new ReserveResult(true, OWNERSHIP);
    }

    public CaptureResult capturePreservation(String owner) {
        String validOwner = requireOwner(owner);
        Instant capturedAt = clock.instant();
        writeTx.executeWithoutResult(tx -> {
            MaintenanceStore.Reservation row = requireActiveOwnedReservation(validOwner);
            requireMatchingOwner(row.ownerId(), validOwner);
            StateCounts counts = currentCounts();
            if (counts.active() > 0) {
                throw new RequestRefusedException(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE);
            }
            store.saveBaseline(validOwner, capturedAt, encodeCounts(counts));
        });
        return new CaptureResult(true, OWNERSHIP);
    }

    public CompareResult comparePreservation(String owner, String contract) {
        String validOwner = requireOwner(owner);
        if (!BASELINE_PRESERVATION_CONTRACT.equals(contract)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return Objects.requireNonNull(readTx.execute(tx -> {
            MaintenanceStore.Reservation row = requireActiveOwnedReservation(validOwner);
            if (row.baselineCapturedAt() == null || row.baselineCountsJson() == null) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            StateCounts captured = decodeCounts(row.baselineCountsJson());
            StateCounts current = currentCounts();
            boolean matched = captured.equals(current);
            return new CompareResult(matched, contract, row.baselineCapturedAt().toEpochMilli(), current.open(), OWNERSHIP);
        }), "compare");
    }

    public ReleaseResult release(String owner, boolean compareRequired, String contract) {
        String validOwner = requireOwner(owner);
        if (contract != null && !compareRequired) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        String effectiveContract = compareRequired ? (contract != null ? contract : BASELINE_PRESERVATION_CONTRACT) : null;
        if (compareRequired && !BASELINE_PRESERVATION_CONTRACT.equals(effectiveContract)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        writeTx.executeWithoutResult(tx -> {
            MaintenanceStore.Reservation row = requireActiveOwnedReservation(validOwner);
            if (compareRequired) {
                if (row.baselineCapturedAt() == null || row.baselineCountsJson() == null) {
                    throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
                }
                StateCounts captured = decodeCounts(row.baselineCountsJson());
                StateCounts current = currentCounts();
                if (!captured.equals(current)) {
                    throw new RequestRefusedException(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE);
                }
            }
            store.release(validOwner);
        });
        return new ReleaseResult(true, OWNERSHIP, contract != null ? BASELINE_PRESERVATION_CONTRACT : null);
    }

    private MaintenanceStore.Reservation requireActiveOwnedReservation(String validOwner) {
        MaintenanceStore.Reservation row = store.reservation()
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED));
        requireMatchingOwner(row.ownerId(), validOwner);
        return row;
    }

    private StateCounts currentCounts() {
        OperationQueueView queue = queueViewProvider.getIfAvailable();
        return queue != null ? queue.counts() : StateCounts.none();
    }

    private static void requireMatchingOwner(String holder, String owner) {
        if (holder != null && !holder.equals(owner)) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    String encodeCounts(StateCounts counts) {
        Map<String, Integer> ordered = new LinkedHashMap<>();
        for (OperationState state : OperationState.values()) {
            Integer val = counts.counts().get(state);
            if (val != null) {
                ordered.put(state.name(), val);
            }
        }
        return jsonMapper.writeValueAsString(ordered);
    }

    StateCounts decodeCounts(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("Maintenance baseline counts payload is missing");
        }
        JsonNode root;
        try {
            root = jsonMapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(json);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Maintenance baseline counts payload is malformed", ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("Maintenance baseline counts payload must be a JSON object");
        }
        if (root.isEmpty()) {
            return StateCounts.none();
        }
        EnumMap<OperationState, Integer> map = new EnumMap<>(OperationState.class);
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            OperationState state;
            try {
                state = OperationState.valueOf(entry.getKey());
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("Unknown operation state in maintenance baseline: " + entry.getKey(), ex);
            }
            JsonNode value = entry.getValue();
            if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
                throw new IllegalStateException("Invalid count value for maintenance baseline state: " + entry.getKey());
            }
            int count = value.intValue();
            if (count < 0) {
                throw new IllegalStateException("Negative count value for maintenance baseline state: " + entry.getKey());
            }
            map.put(state, count);
        }
        return new StateCounts(map);
    }

    private String requireOwner(String owner) {
        String normalized = normalizeOptionalOwner(owner);
        if (normalized == null) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return normalized;
    }

    private String normalizeOptionalOwner(String owner) {
        if (owner == null || Utf8Text.hasInvalidOrHiddenCharacters(owner)) {
            return null;
        }
        String trimmed = owner.trim();
        return trimmed.isEmpty() || trimmed.length() > 128 ? null : trimmed;
    }

    public record Capabilities(String ownership, String baselineComparison) {
    }

    public record Status(String status, boolean reserved, Long reservedAt, String owner, String ownership) {
    }

    public record ReserveResult(boolean reserved, String ownership) {
    }

    public record CaptureResult(boolean captured, String ownership) {
    }

    public record CompareResult(boolean matched, String comparisonContract, long capturedAt, int openCount, String ownership) {
    }

    public record ReleaseResult(boolean released, String ownership, String comparisonContract) {
    }
}
