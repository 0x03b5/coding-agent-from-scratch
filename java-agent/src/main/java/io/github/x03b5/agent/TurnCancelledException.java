package io.github.x03b5.agent;

/**
 * 当前对话轮次被外部信号（例如 ACP {@code session/cancel}）主动取消时抛出。
 * {@link Agent#send} 捕获该异常后不会提交未完成的上下文与用量统计，也不会污染磁盘会话文件。
 */
public final class TurnCancelledException extends RuntimeException {
    public TurnCancelledException(String message) {
        super(message);
    }

    public TurnCancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}
