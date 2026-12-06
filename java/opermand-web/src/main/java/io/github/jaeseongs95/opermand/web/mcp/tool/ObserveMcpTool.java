package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;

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
            try {
                observation = operations.observe(targetOp.id(), Duration.ofMillis(waitMs), new CancelSource(), callerOwner)
                    .toCompletableFuture()
                    .join();
            } catch (CompletionException ce) {
                if (ce.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw ce;
            }
            OutputPage page = includeOutput ? presenter.readObserveOutputPage(observation.operation(), cursor, maxBytes) : null;
            return presenter.presentOperation(observation.operation(), observation.waitTimedOut(), page);
        });
    }
}
