package io.github.jaeseongs95.opermand.app.operation;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;


import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.classify.CommandClass;
import io.github.jaeseongs95.opermand.domain.command.SensitiveText;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;

/**
 * The read-only command path (2.x {@code commands.run}, cases A-467 to A-469, B-356, B-358): a command the target's platform classifies as read-only is submitted and the
 * intake's judgment queues it under the server's read authority like any operation, so it shares the scheduler and its limits with every other operation; then the
 * caller waits for the result up to the wait limit. Nothing here runs a command: the dispatcher does. The owner's deny list applies here as it does to every command
 * (decision Q2; 2.x did not look at it), so a read-only command the list forbids is stored as denied and is not started.
 *
 * <p>The refusals are the contract's own and never show text of the transport: a command that is not read-only is {@code READ_COMMAND_REQUIRES_APPROVAL}, one that could
 * not be started (denied by the owner's list) is {@code READ_COMMAND_NOT_STARTED}, one whose outcome is unknown is
 * {@code READ_COMMAND_EXECUTION_UNKNOWN}. The method blocks the calling thread while it waits.
 */
public class ReadCommandService {

    private final CurrentTargets targets;
    private final TargetPlatformRegistry platforms;
    private final OperationIntake intake;
    private final OperationsService operations;
    private final Digester digester;
    private final LongSupplier nanoClock;

    public ReadCommandService(CurrentTargets targets, TargetPlatformRegistry platforms, OperationIntake intake, OperationsService operations, Digester digester, Clock clock) {
        this(targets, platforms, intake, operations, digester, clock, System::nanoTime);
    }

    public ReadCommandService(
        CurrentTargets targets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        Digester digester,
        Clock clock,
        LongSupplier nanoClock
    ) {
        this.targets = targets;
        this.platforms = platforms;
        this.intake = intake;
        this.operations = operations;
        this.digester = digester;
        Objects.requireNonNull(clock, "clock");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /** Runs the read-only command and returns the operation as it is after the wait: ended, or still running when the wait limit passed. */
    public Operation run(ReadCommandRequest request) {
        ResolvedTarget target = targets.require(request.target());
        TargetPlatform platform = platforms.platformOf(target.target().os());
        CommandClass commandClass = platform.classify(request.command()).forMultiline(request.command()).commandClass();
        if (commandClass != CommandClass.READ_ONLY || new SensitiveText(request.command().value()).isSensitive()) {
            throw new RequestRefusedException(RequestErrorCode.READ_COMMAND_REQUIRES_APPROVAL);
        }
        NewOperation spec = NewOperation.of(digester, request.key(), request.owner(), target.target().id(), target.revision(), target.target().readProfile(),
            new CommandInput(request.command(), request.callerContext(), request.displayContext()), new ConflictKey.None(), new Deadline.None());
        Operation submitted;
        try {
            submitted = intake.submit(spec);
        } catch (DispatchRefusedException e) {
            throw new RequestRefusedException(RequestErrorCode.READ_COMMAND_NOT_STARTED, e);
        }
        if (submitted.state() == OperationState.DENIED) {
            throw new RequestRefusedException(RequestErrorCode.READ_COMMAND_NOT_STARTED);
        }
        if (submitted.state() == OperationState.PENDING) {
            operations.cancel(submitted.id());
            throw new RequestRefusedException(RequestErrorCode.READ_COMMAND_NOT_STARTED);
        }
        Operation result = awaitEnd(submitted.id(), request.waitLimit());
        if (result.state() == OperationState.UNKNOWN) {
            throw new RequestRefusedException(RequestErrorCode.READ_COMMAND_EXECUTION_UNKNOWN);
        }
        return result;
    }

    private Operation awaitEnd(OperationId id, Duration limit) {
        long startNanos = nanoClock.getAsLong();
        long limitNanos = toLimitNanos(limit);
        Operation current = observe(id, limit);
        while (!current.state().isTerminal()) {
            long elapsed = nanoClock.getAsLong() - startNanos;
            long remainingNanos = limitNanos - elapsed;
            if (remainingNanos <= 0L) {
                return current;
            }
            current = observe(id, Duration.ofNanos(remainingNanos));
        }
        return current;
    }

    private static long toLimitNanos(Duration limit) {
        if (limit.isNegative() || limit.isZero()) {
            return 0L;
        }
        try {
            return limit.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private Operation observe(OperationId id, Duration wait) {
        try {
            return operations.observe(id, wait, new CancelSource()).toCompletableFuture().join().operation();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}
