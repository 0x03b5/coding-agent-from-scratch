package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.StreamEvent;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.Reader;
import java.util.StringJoiner;

/** 空行分隔事件。一次网络读取可能包含半个事件或多个事件。 */
final class SseReader {
    private final BufferedReader reader;

    SseReader(Reader reader) {
        this.reader = new BufferedReader(reader);
    }

    /**
     * 将同一条响应流交给一个新的累积器。遇到协议终止标志就返回，意外 EOF 仍然报错。
     * @param eventType 反序列化时使用的帧类型
     * @param accumulator 此次请求独有的协议状态
     * @param <E> 事件 DTO 类型
     * @return 已完成的助手消息
     * @throws IOException 流中断、服务端错误或协议校验失败
     */
    <E extends StreamEvent> AssistantMessage read(Class<E> eventType, StreamAccumulator<E> accumulator)
            throws IOException {
        while (!accumulator.isCompleted()) {
            E event = next(eventType);
            if (event == null) accumulator.onDone();
            else accumulator.accept(event);
        }
        return accumulator.finish();
    }

    // 只有 Chat Completions 的显式 [DONE] 返回 null，连接提前关闭视为失败。
    <T extends StreamEvent> T next(Class<T> eventType) throws IOException {
        var data = new StringJoiner("\n");
        String event = "";
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.startsWith("event:")) {
                event = line.substring(6).strip();
            } else if (line.startsWith("data:")) {
                data.add(line.substring(5).stripLeading());
            } else if (line.isEmpty()) {
                if (data.length() == 0) {
                    event = "";
                    continue;
                }
                if (data.toString().equals("[DONE]")) return null;
                T frame = HttpLlmClient.JSON.readValue(data.toString(), eventType);
                if (frame == null) throw new IOException("SSE 事件缺少 JSON 对象");
                if (event.equals("error") || frame.error() != null || "error".equals(frame.type())) {
                    throw new IOException("模型在流式输出期间报告错误");
                }
                return frame;
            }
        }
        throw new EOFException("流在完成事件前中断");
    }
}
