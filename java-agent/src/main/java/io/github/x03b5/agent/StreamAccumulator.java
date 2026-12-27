package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.StreamEvent;
import java.io.IOException;

/**
 * 一次 HTTP 请求对应一个累积器。只保存本次回复的分片，不跨轮次复用。
 * 读取器负责 SSE 分帧，累积器负责各协议的结束条件和增量组装，DTO 负责校验完整回复。
 * @param <E> 协议的 JSON 事件类型
 */
interface StreamAccumulator<E extends StreamEvent> {
    /**
     * 接收一帧。只有可见文字可以立即输出，工具调用必须等到完整回复通过校验。
     * @param event 已反序列化的事件
     * @throws IOException 前后帧不匹配或服务端报告失败
     */
    void accept(E event) throws IOException;

    /**
     * Chat 以非 JSON 的 [DONE] 结束。其他协议提前收到它时不能提交半截回答。
     * @throws IOException 本协议需要独立的 JSON 完成事件
     */
    default void onDone() throws IOException {
        throw new IOException("缺少协议完成事件，意外收到 [DONE]");
    }

    /** @return 是否已收到本协议的完成信号，收到后停止读取而无需等待断开连接 */
    boolean isCompleted();

    /**
     * @return 校验通过的内部助手消息
     * @throws IOException 响应未结束、工具参数不完整或停止原因异常
     */
    AssistantMessage finish() throws IOException;
}
