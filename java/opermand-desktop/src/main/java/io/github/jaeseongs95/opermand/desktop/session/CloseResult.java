package io.github.jaeseongs95.opermand.desktop.session;

import java.util.Objects;

import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;

/**
 * Result of closing a desktop session, pairing the final session snapshot with the SSH forward teardown receipt.
 */
public record CloseResult(DesktopSessionSnapshot session, TeardownReceipt teardown) {

    public CloseResult {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(teardown, "teardown");
    }
}
