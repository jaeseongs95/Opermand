package io.github.jaeseongs95.opermand.desktop.session;

import java.util.Objects;

/**
 * Receipt returned after dispatching a desktop input request.
 */
public record InputReceipt(String sessionId, long sequence, String requestKey, String state) {

    public static final String SENT = "sent";

    public InputReceipt {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(state, "state");
    }
}
