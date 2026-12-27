package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.tools.ToolRisk;

/**
 * 提交给 {@link ToolApprover} 的审批请求上下文。
 */
public record ApprovalRequest(String toolName, ToolRisk risk, String summary, JsonNode input) {
}
