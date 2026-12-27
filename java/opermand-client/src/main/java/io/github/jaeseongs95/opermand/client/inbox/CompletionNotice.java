package io.github.jaeseongs95.opermand.client.inbox;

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
        operationKey = normalizeOptional(operationKey, "operationKey");
        target = normalizeOptional(target, "target");
        outcome = requireNonBlank(outcome, "outcome");
        createdAt = requireNonBlank(createdAt, "createdAt");
        if (ackedAt == null || ackedAt.isEmpty()) {
            ackedAt = null;
        } else {
            io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(ackedAt, "ackedAt");
        }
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

    private static String normalizeOptional(String value, String name) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(value, name);
        return value;
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(value, name);
        return value;
    }
}
