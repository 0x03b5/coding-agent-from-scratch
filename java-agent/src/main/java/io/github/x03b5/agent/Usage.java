package io.github.x03b5.agent;

/**
 * 单次模型调用的 Token 用量统计。
 */
public record Usage(long inputTokens, long outputTokens, long totalTokens) {
    public static final Usage ZERO = new Usage(0, 0, 0);

    public static Usage of(long inputTokens, long outputTokens) {
        return new Usage(inputTokens, outputTokens, inputTokens + outputTokens);
    }

    public Usage plus(Usage other) {
        if (other == null) {
            return this;
        }
        return new Usage(
                inputTokens + other.inputTokens,
                outputTokens + other.outputTokens,
                totalTokens + other.totalTokens);
    }
}
