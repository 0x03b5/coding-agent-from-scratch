package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.Responses.Event;
import java.io.IOException;
import java.util.function.Consumer;

/** Responses 以 response.completed 的完整 output 为准，避免把函数参数增量执行两遍。 */
final class ResponsesStreamAccumulator implements StreamAccumulator<Event> {
    private final Consumer<String> onText;
    private boolean emitted;
    private AssistantMessage reply;

    ResponsesStreamAccumulator(Consumer<String> onText) {
        this.onText = onText;
    }

    @Override
    public void accept(Event event) throws IOException {
        if (event.type() == null) throw new IOException("Responses 事件缺少 type");
        switch (event.type()) {
            case "response.output_text.delta", "response.refusal.delta" -> {
                if (event.delta() != null && !event.delta().isEmpty()) {
                    onText.accept(event.delta());
                    emitted = true;
                }
            }
            case "response.completed" -> {
                if (event.response() == null) throw new IOException("缺少完整 response");
                reply = event.response().toAssistantMessage();
                // 有些兼容服务只发完成快照，已输出过增量时不要重复打印。
                if (!emitted && !reply.message().isEmpty()) onText.accept(reply.message());
            }
            case "response.failed", "response.incomplete", "response.cancelled" ->
                    throw new IOException("Responses 流未完成：" + event.type());
        }
    }

    @Override
    public boolean isCompleted() {
        return reply != null;
    }

    @Override
    public AssistantMessage finish() throws IOException {
        if (reply == null) throw new IOException("缺少 response.completed");
        return reply;
    }
}
