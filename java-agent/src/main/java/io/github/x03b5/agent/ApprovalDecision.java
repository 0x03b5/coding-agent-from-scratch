package io.github.x03b5.agent;

/**
 * 用户对高风险工具调用的审批结果。
 */
public enum ApprovalDecision {
    /** 仅允许本次调用。 */
    ALLOW_ONCE,
    /** 本会话内后续同名工具自动放行（{@link Agent#reset()} 后清空）。 */
    ALLOW_SESSION,
    /** 拒绝本次调用，不执行工具并将拒绝原因回填给模型。 */
    DENY,
    /** 被 BeforeToolHook 拦截，未进入审批与执行阶段。 */
    BLOCKED_BY_HOOK
}
