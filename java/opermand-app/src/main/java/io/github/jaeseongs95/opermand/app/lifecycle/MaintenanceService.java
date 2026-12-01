package io.github.jaeseongs95.opermand.app.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;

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
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;
    private final AtomicReference<String> reservedOwner = new AtomicReference<>();
    private final AtomicReference<BaselineSnapshot> baseline = new AtomicReference<>();

    @Autowired
    public MaintenanceService(MaintenanceStore store, ObjectProvider<OperationQueueView> queueViewProvider, Clock clock,
                              PlatformTransactionManager transactionManager) {
        this(store, queueViewProvider, clock, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public MaintenanceService(MaintenanceStore store, OperationQueueView queueView, Clock clock) {
        this(store, fixedProvider(queueView), clock, TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private MaintenanceService(MaintenanceStore store, ObjectProvider<OperationQueueView> queueViewProvider, Clock clock,
                               TransactionOperations readTx, TransactionOperations writeTx) {
        this.store = Objects.requireNonNull(store, "store");
        this.queueViewProvider = Objects.requireNonNull(queueViewProvider, "queueViewProvider");
        this.clock = Objects.requireNonNull(clock, "clock");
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
        record Row(boolean occupied, Instant reservedAt) {
        }
        Row row = Objects.requireNonNull(readTx.execute(tx -> new Row(store.occupied(), store.reservedAt().orElse(null))), "status");
        if (!row.occupied()) {
            return new Status("idle", false, null, null, OWNERSHIP);
        }
        String holder = reservedOwner.get();
        String state = (normalizedOwner != null && normalizedOwner.equals(holder)) ? "reserved-by-owner" : "reserved";
        return new Status(state, true, row.reservedAt() != null ? row.reservedAt().toEpochMilli() : null, holder, OWNERSHIP);
    }

    public ReserveResult reserve(String owner) {
        String validOwner = requireOwner(owner);
        Instant now = clock.instant();
        writeTx.executeWithoutResult(tx -> store.reserve(now));
        reservedOwner.set(validOwner);
        baseline.set(null);
        return new ReserveResult(true, OWNERSHIP);
    }

    public CaptureResult capturePreservation(String owner) {
        String validOwner = requireOwner(owner);
        StateCounts counts = Objects.requireNonNull(readTx.execute(tx -> {
            if (!store.occupied()) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            requireMatchingOwner(validOwner);
            OperationQueueView queue = queueViewProvider.getIfAvailable();
            return queue != null ? queue.counts() : StateCounts.none();
        }), "counts");
        if (counts.active() > 0) {
            throw new RequestRefusedException(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE);
        }
        baseline.set(new BaselineSnapshot(validOwner, clock.instant(), counts));
        return new CaptureResult(true, OWNERSHIP);
    }

    public CompareResult comparePreservation(String owner, String contract) {
        String validOwner = requireOwner(owner);
        if (!BASELINE_PRESERVATION_CONTRACT.equals(contract)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        StateCounts current = Objects.requireNonNull(readTx.execute(tx -> {
            if (!store.occupied()) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            requireMatchingOwner(validOwner);
            OperationQueueView queue = queueViewProvider.getIfAvailable();
            return queue != null ? queue.counts() : StateCounts.none();
        }), "counts");
        BaselineSnapshot captured = baseline.get();
        if (captured == null || !captured.owner().equals(validOwner)) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
        boolean matched = captured.counts().equals(current);
        return new CompareResult(matched, contract, captured.capturedAt().toEpochMilli(), current.open(), OWNERSHIP);
    }

    public ReleaseResult release(String owner, boolean compareRequired, String contract) {
        String validOwner = requireOwner(owner);
        if (contract != null && !compareRequired) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        if (compareRequired) {
            String effectiveContract = contract != null ? contract : BASELINE_PRESERVATION_CONTRACT;
            CompareResult comparison = comparePreservation(validOwner, effectiveContract);
            if (!comparison.matched()) {
                throw new RequestRefusedException(OperationErrorCode.OPERATION_PRESERVATION_NOT_IDLE);
            }
        }
        writeTx.executeWithoutResult(tx -> {
            requireMatchingOwner(validOwner);
            store.release();
        });
        reservedOwner.set(null);
        baseline.set(null);
        return new ReleaseResult(true, OWNERSHIP, contract != null ? BASELINE_PRESERVATION_CONTRACT : null);
    }

    private void requireMatchingOwner(String owner) {
        String holder = reservedOwner.get();
        if (holder != null && !holder.equals(owner)) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    private String requireOwner(String owner) {
        String normalized = normalizeOptionalOwner(owner);
        if (normalized == null) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return normalized;
    }

    private String normalizeOptionalOwner(String owner) {
        if (owner == null) {
            return null;
        }
        String trimmed = owner.trim();
        return trimmed.isEmpty() || trimmed.length() > 128 ? null : trimmed;
    }

    private record BaselineSnapshot(String owner, Instant capturedAt, StateCounts counts) {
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
