package io.github.jaeseongs95.opermand.client.watch;

import java.io.Serial;
import java.net.URI;
import java.util.List;

/**
 * Transport abstraction for observing Opermand operation state transitions over the admin/device HTTP API.
 */
public interface OperationObserver {

    ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs);

    ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs);

    /**
     * Capability-scoped multiplexed watch ({@code POST /api/operations/watch}).
     * Default implementation signals {@code batchSupported = false} so callers gracefully fall back
     * to legacy per-operation {@link #observeById} / {@link #observeByKey} calls on older servers.
     */
    default BatchWatchResult watchBatch(
        URI adminOrigin,
        String authorizationHeader,
        List<BatchWatchTarget> targets,
        long waitMs
    ) {
        return new BatchWatchResult(false, List.of(), false);
    }

    record ObservedOperation(
        String id,
        String operationKey,
        String targetId,
        String state,
        Boolean failed,
        String failureCode,
        Integer exitCode,
        boolean waitTimedOut
    ) {
    }

    record BatchWatchTarget(String id, String operationKey, long afterVersion) {
    }

    record BatchWatchItemResult(
        String id,
        String operationKey,
        BatchWatchItemStatus status,
        Long version,
        ObservedOperation operation
    ) {
        public BatchWatchItemResult {
            status = status == null ? BatchWatchItemStatus.UNKNOWN : status;
        }
    }

    record BatchWatchResult(boolean batchSupported, List<BatchWatchItemResult> items, boolean timedOut) {
    }

    final class OperationObserveException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;
        private final int statusCode;
        private final String errorCode;
        private final boolean retryable;

        public OperationObserveException(int statusCode, String errorCode, boolean retryable, String message) {
            super(message);
            this.statusCode = statusCode;
            this.errorCode = errorCode;
            this.retryable = retryable;
        }

        public OperationObserveException(int statusCode, String errorCode, boolean retryable, String message, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
            this.errorCode = errorCode;
            this.retryable = retryable;
        }

        public int statusCode() {
            return statusCode;
        }

        public String errorCode() {
            return errorCode;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
