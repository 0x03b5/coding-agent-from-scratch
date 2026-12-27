package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.ToolRisk;

/**
 * 结构化工具审计事件，记录每次工具调用的风险级别、审批决策、耗时与结果状态。
 */
public record AuditEvent(
        String timestamp,
        String toolName,
        ToolRisk risk,
        ApprovalDecision decision,
        long durationMs,
        boolean error,
        String summary) {
}
