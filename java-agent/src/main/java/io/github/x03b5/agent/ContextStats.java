package io.github.x03b5.agent;

/**
 * 当前上下文窗口的 Token 估算、预算占比与压缩次数统计。
 */
public record ContextStats(
        int messageCount,
        int estimatedTokens,
        int maxContextTokens,
        int thresholdTokens,
        int compactions) {

    public double utilizationPercent() {
        if (maxContextTokens <= 0) {
            return 0.0;
        }
        return (estimatedTokens * 100.0) / maxContextTokens;
    }

    public boolean overThreshold() {
        return estimatedTokens >= thresholdTokens;
    }

    public String format() {
        return String.format(
                "上下文预算：~%d / %d tokens (%.1f%%) | 消息 %d 条 | 已压缩 %d 次",
                estimatedTokens, maxContextTokens, utilizationPercent(), messageCount, compactions);
    }
}
