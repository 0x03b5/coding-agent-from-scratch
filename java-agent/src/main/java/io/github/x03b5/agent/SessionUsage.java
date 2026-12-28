package io.github.x03b5.agent;

/**
 * 当前会话的累计请求数、Token 用量与模型调用延迟统计。
 */
public record SessionUsage(long requests, long inputTokens, long outputTokens, long totalTokens, long totalLatencyMs) {
    public static final SessionUsage ZERO = new SessionUsage(0, 0, 0, 0, 0);

    public SessionUsage record(Usage usage, long durationMs) {
        Usage safe = usage == null ? Usage.ZERO : usage;
        long latency = Math.max(0, durationMs);
        return new SessionUsage(
                requests + 1,
                inputTokens + safe.inputTokens(),
                outputTokens + safe.outputTokens(),
                totalTokens + safe.totalTokens(),
                totalLatencyMs + latency);
    }

    /**
     * 合并另一段会话/子代理累计的请求数、Token 与耗时统计。
     */
    public SessionUsage merge(SessionUsage other) {
        if (other == null || other.equals(ZERO)) {
            return this;
        }
        return new SessionUsage(
                requests + Math.max(0, other.requests),
                inputTokens + Math.max(0, other.inputTokens),
                outputTokens + Math.max(0, other.outputTokens),
                totalTokens + Math.max(0, other.totalTokens),
                totalLatencyMs + Math.max(0, other.totalLatencyMs));
    }

    public String format() {
        return String.format(
                "会话统计：请求 %d 次 | 输入 %d tokens | 输出 %d tokens | 总计 %d tokens | 累计耗时 %d ms",
                requests, inputTokens, outputTokens, totalTokens, totalLatencyMs);
    }
}
