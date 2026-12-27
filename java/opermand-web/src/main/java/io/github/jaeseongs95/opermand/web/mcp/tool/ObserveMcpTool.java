package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.Observation;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code observe}. */
public final class ObserveMcpTool implements McpTool {

    private static final long OBSERVE_WAIT_GRACE_MS = 5_000L;

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final OperationJournal journal;
    private final OperationsService operations;

    public ObserveMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        OperationJournal journal,
        OperationsService operations
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    @Override
    public String toolName() {
        return "observe";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, OperationData.class, OutputPage.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            Map<String, Object> args = support.safeArgs(request);
            boolean hasId = support.hasNonNull(args, "id");
            boolean hasKey = support.hasNonNull(args, "operationKey");
            if (hasId == hasKey) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_LOOKUP_REQUIRED);
            }
            boolean includeOutput = support.optBoolean(args, "includeOutput", false);
            long cursor = support.optLong(args, "cursor", 0L);
            if (cursor < 0L) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            int maxBytes = support.optIntInRange(args, "maxBytes", 4096, 4, OperationViewPresenter.OUTPUT_PAGE_BYTES, RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!includeOutput && (cursor != 0L || maxBytes != 4096)) {
                throw new RequestRefusedException(RequestErrorCode.OUTPUT_READ_NOT_REQUESTED);
            }
            long waitMs = support.optLong(args, "waitMs", 0L);
            if (waitMs < 0L || waitMs > OperationViewPresenter.MAX_WAIT_MS) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }

            OwnerId callerOwner = support.resolveCallerOwner();
            Operation targetOp;
            if (hasId) {
                targetOp = journal.find(support.parseOpId(support.requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED)))
                    .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            } else {
                targetOp = journal.findByRequestKey(support.parseKey(
                    support.requireString(args, "operationKey", RequestErrorCode.OPERATION_LOOKUP_REQUIRED),
                    OperationErrorCode.INVALID_OPERATION_REQUEST_KEY
                )).orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            }
            if (!targetOp.owner().equals(callerOwner)) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }

            Observation observation;
            CancelSource cancel = new CancelSource();
            try {
                observation = operations.observe(targetOp.id(), Duration.ofMillis(waitMs), cancel, callerOwner)
                    .toCompletableFuture()
                    .get(waitMs + OBSERVE_WAIT_GRACE_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED, ie);
            } catch (TimeoutException te) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED, te);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new CompletionException(cause != null ? cause : ee);
            } finally {
                cancel.cancel();
            }
            OutputPage page = includeOutput ? presenter.readObserveOutputPage(observation.operation(), cursor, maxBytes) : null;
            return presenter.presentOperation(observation.operation(), observation.waitTimedOut(), page);
        });
    }
}
