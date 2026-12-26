package io.github.jaeseongs95.opermand.app.operation;

import io.github.jaeseongs95.opermand.domain.operation.Operation;

/**
 * Something that has to happen once when an operation reaches a terminal state: the file service unpins the artifact of an upload, the output store starts the clock of
 * the retention. The listeners are beans; adding one does not change a use case (open for extension). Every listener must be idempotent.
 * At startup and every minute, {@code SettlementRecovery} replays ended operations that still hold an artifact or an action, recovering lost or failed notifications from stored state.
 * A failure of a listener is logged and never changes the operation.
 */
public interface TerminalOperationListener {

    void onTerminal(Operation operation);
}
