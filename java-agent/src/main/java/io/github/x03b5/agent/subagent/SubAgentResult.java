package io.github.x03b5.agent.subagent;

import io.github.x03b5.agent.Usage;

/**
 * 单个子代理任务的执行结果（包含成功/失败状态、最终回答、错误信息、Token 用量与耗时）。
 */
public record SubAgentResult(
        String id,
        String role,
        boolean success,
        String output,
        String error,
        Usage usage,
        long durationMs) {

    public SubAgentResult {
        id = id == null ? "" : id;
        role = role == null ? SubAgentTask.DEFAULT_ROLE : role;
        output = output == null ? "" : output;
        error = error == null ? "" : error;
        usage = usage == null ? Usage.ZERO : usage;
        durationMs = Math.max(0, durationMs);
    }
}
