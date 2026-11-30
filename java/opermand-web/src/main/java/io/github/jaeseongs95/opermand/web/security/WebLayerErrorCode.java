package io.github.jaeseongs95.opermand.web.security;

import org.springframework.http.HttpStatus;

/**
 * The six HTTP-only web-layer security refusal codes defined in {@code envelope.schema.json} ({@code x-portal-errorCodes.webLayerCodes}, stage 4 design B-7, A.3).
 * Never part of the 217-code domain {@code ErrorCode} enums and never emitted in MCP envelopes.
 */
public enum WebLayerErrorCode {
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, false),
    FORBIDDEN(HttpStatus.FORBIDDEN, false),
    CSRF_REJECTED(HttpStatus.FORBIDDEN, false),
    ORIGIN_REJECTED(HttpStatus.FORBIDDEN, false),
    LOGIN_THROTTLED(HttpStatus.TOO_MANY_REQUESTS, true),
    LOGIN_BUSY(HttpStatus.SERVICE_UNAVAILABLE, true);

    private final HttpStatus status;
    private final boolean retryable;

    WebLayerErrorCode(HttpStatus status, boolean retryable) {
        this.status = status;
        this.retryable = retryable;
    }

    public HttpStatus status() {
        return status;
    }

    public boolean retryable() {
        return retryable;
    }
}
