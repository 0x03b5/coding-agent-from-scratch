package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 第一阶段单轮 Agent：每次 send() 都从全新上下文 [SystemMessage, UserMessage] 开始执行一次 AgentLoop。
 */
public class Agent {
    private static final Message SYSTEM = new Message.SystemMessage(
            "你是一个编程助手。需要本机信息时请调用工具，根据实际结果回答。");
    private final AgentLoop loop;

    public Agent(LlmClient client, List<AgentTool> tools) {
        this.loop = new AgentLoop(client, tools);
    }

    public List<Message> send(String input) throws IOException, InterruptedException {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("请输入问题");
        }
        List<Message> messages = new ArrayList<>();
        messages.add(SYSTEM);
        messages.add(new Message.UserMessage(input));
        loop.run(messages);
        return List.copyOf(messages);
    }
}
