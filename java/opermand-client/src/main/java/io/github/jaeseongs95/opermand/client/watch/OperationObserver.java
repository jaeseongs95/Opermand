package io.github.jaeseongs95.opermand.client.watch;

import java.net.URI;

/**
 * Transport abstraction for observing Opermand operation state transitions over the admin/device HTTP API.
 */
public interface OperationObserver {

    ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs);

    ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs);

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

    final class OperationObserveException extends RuntimeException {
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
