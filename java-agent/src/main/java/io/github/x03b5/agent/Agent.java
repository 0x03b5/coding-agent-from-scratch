package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

// 一个 Agent 实例对应一个串行、内存中的对话。
public class Agent {
    private static final Message SYSTEM = new Message.SystemMessage(
            "你是一个编程助手。需要本机信息时请调用工具，根据实际结果回答。");
    private final AgentLoop loop;
    private List<Message> history = List.of(SYSTEM);

    public Agent(LlmClient client, List<AgentTool> tools) {
        this.loop = new AgentLoop(client, tools);
    }

    public List<Message> send(String input) throws IOException, InterruptedException {
        return send(input, null);
    }

    // 传入 onText 时使用流式请求，每收到一段可见文本就回调一次。
    public List<Message> send(String input, Consumer<String> onText) throws IOException, InterruptedException {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("请输入问题");
        }
        // 整轮成功才提交，避免中断后下一次请求带上孤立的工具调用或半截回答。
        List<Message> pending = new ArrayList<>(history);
        pending.add(new Message.UserMessage(input));
        loop.run(pending, onText);
        history = List.copyOf(pending);
        return history;
    }

    public void reset() {
        history = List.of(SYSTEM);
    }
}
