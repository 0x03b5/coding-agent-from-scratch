package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.List;

/**
 * 模型客户端最小抽象：传入完整消息列表与可用工具，返回一次非流式模型回复。
 */
@FunctionalInterface
public interface LlmClient {
    Message.AssistantMessage chat(List<Message> messages, List<AgentTool> tools)
            throws IOException, InterruptedException;
}
