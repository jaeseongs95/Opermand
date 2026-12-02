package io.github.jaeseongs95.opermand.client.inbox;

import java.util.Objects;

/**
 * Metadata-only completion inbox entry stored locally for host hook pickup and explicit ACK.
 */
public record CompletionNotice(
    String receipt,
    String claim,
    String host,
    String sessionId,
    String requestId,
    String operationKey,
    String target,
    String outcome,
    int exitCode,
    boolean terminal,
    String createdAt,
    String ackedAt
) {

    public CompletionNotice {
        receipt = requireNonBlank(receipt, "receipt");
        claim = requireNonBlank(claim, "claim");
        host = requireNonBlank(host, "host");
        sessionId = requireNonBlank(sessionId, "sessionId");
        requestId = requireNonBlank(requestId, "requestId");
        operationKey = operationKey == null ? "" : operationKey.trim();
        target = target == null ? "" : target.trim();
        outcome = requireNonBlank(outcome, "outcome");
        createdAt = requireNonBlank(createdAt, "createdAt");
        ackedAt = ackedAt != null && ackedAt.isBlank() ? null : ackedAt;
    }

    public boolean isPending() {
        return ackedAt == null;
    }

    public CompletionNotice acknowledge(String timestamp) {
        return new CompletionNotice(
            receipt,
            claim,
            host,
            sessionId,
            requestId,
            operationKey,
            target,
            outcome,
            exitCode,
            terminal,
            createdAt,
            requireNonBlank(timestamp, "timestamp")
        );
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return Objects.requireNonNull(value.trim());
    }
}
