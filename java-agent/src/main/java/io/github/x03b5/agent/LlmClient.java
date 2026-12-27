package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

@FunctionalInterface
public interface LlmClient {
    Message.AssistantMessage chat(List<Message> messages, List<AgentTool> tools)
            throws IOException, InterruptedException;

    // 离线模型等不支持流式的实现只回调一次。三个 HTTP 客户端都覆盖此方法。
    default Message.AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException, InterruptedException {
        var reply = chat(messages, tools);
        if (!reply.message().isEmpty()) onText.accept(reply.message());
        return reply;
    }
}
