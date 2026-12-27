package io.github.x03b5.agent;

/**
 * 非只读工具执行前的权限审批回调。
 */
@FunctionalInterface
public interface ToolApprover {
    /** 安全默认：拒绝所有非只读工具调用（fail-closed）。 */
    ToolApprover DENY_ALL = request -> ApprovalDecision.DENY;

    /** 自动放行（对应 CLI {@code --auto-approve} 或受控测试）。 */
    ToolApprover ALLOW_ALL = request -> ApprovalDecision.ALLOW_ONCE;

    ApprovalDecision approve(ApprovalRequest request);
}
