package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;

/** MCP tool implementation for {@code show-ui-probe}. */
public final class ShowUiProbeMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final UiApprovalJobPresenter jobPresenter;

    public ShowUiProbeMcpTool(McpEnvelopeFormatter formatter, UiApprovalJobPresenter jobPresenter) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
    }

    @Override
    public String toolName() {
        return "show-ui-probe";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of();
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(UiApprovalJobPresenter.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executeUi(() -> {
            boolean enabled = jobPresenter.isUiInteractiveEnabled();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("probe", "SSH_UI_PUBLIC_PROBE");
            payload.put("uiEnabled", enabled);
            Map<String, Object> metaDetails = new LinkedHashMap<>();
            metaDetails.put("bridgeDisplayName", jobPresenter.bridgeDisplayName());
            metaDetails.put("targetDisplayName", jobPresenter.targetDisplayName());
            metaDetails.put("privateMarker", "SSH_UI_PRIVATE_PROBE_NOT_FOR_MODEL");
            metaDetails.put("uiEnabled", enabled);
            metaDetails.put("namespace", "opermand");
            metaDetails.put("webUrl", jobPresenter.adminOriginOrEmpty());
            return new UiResult(payload, Map.of("sshApproval", metaDetails));
        });
    }
}
