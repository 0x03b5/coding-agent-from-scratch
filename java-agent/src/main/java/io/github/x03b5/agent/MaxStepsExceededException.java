package io.github.x03b5.agent;

/**
 * 单轮对话达到最大工具调用步数上限时抛出。
 * 继承 {@link IllegalStateException} 以保持既有调用方与测试的完全向后兼容，
 * 同时便于 ACP Server 精确映射为 {@code stopReason = "max_turn_requests"}。
 */
public final class MaxStepsExceededException extends IllegalStateException {
    private final int maxSteps;

    public MaxStepsExceededException(int maxSteps) {
        super("达到模型调用上限 " + maxSteps + "，停止执行");
        this.maxSteps = maxSteps;
    }

    public int maxSteps() {
        return maxSteps;
    }
}
