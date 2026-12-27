package io.github.x03b5.agent;

/**
 * 一次上下文压缩操作的统计与摘要结果。
 */
public record CompactionResult(
        boolean compacted,
        int beforeMessages,
        int afterMessages,
        int beforeTokens,
        int afterTokens,
        String summary) {
}
