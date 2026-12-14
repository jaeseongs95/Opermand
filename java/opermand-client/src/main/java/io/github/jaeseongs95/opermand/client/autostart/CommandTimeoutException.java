package io.github.jaeseongs95.opermand.client.autostart;

import java.io.Serial;

/**
 * Signals that a child process executed by {@link CommandRunner} exceeded its execution timeout.
 */
public final class CommandTimeoutException extends IllegalStateException {

    @Serial
    private static final long serialVersionUID = 1L;

    public CommandTimeoutException(String message) {
        super(message);
    }

    public CommandTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
