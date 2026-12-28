package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.tools.ToolRisk;

/**
 * 提交给 {@link ToolApprover} 的审批请求上下文。
 */
public record ApprovalRequest(String toolName, ToolRisk risk, String summary, JsonNode input, String toolUseId) {
    public ApprovalRequest {
        toolUseId = toolUseId == null ? "" : toolUseId;
    }

    public ApprovalRequest(String toolName, ToolRisk risk, String summary, JsonNode input) {
        this(toolName, risk, summary, input, "");
    }
}
