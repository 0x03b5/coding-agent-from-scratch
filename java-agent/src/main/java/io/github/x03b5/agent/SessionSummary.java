package io.github.x03b5.agent;

/**
 * 会话列表展示用的轻量摘要信息。
 */
public record SessionSummary(
        String sessionId,
        String protocol,
        String model,
        String updatedAt,
        int messageCount,
        long totalTokens,
        int compactions) {
}
