package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 核心 Agent Loop：模型思考 →（可选）调用工具 → 回填结果 → 再次请求模型，直到给出最终回答或达到步数上限。
 */
public class AgentLoop {
    static final int MAX_STEPS = 8;
    private final LlmClient client;
    private final List<AgentTool> tools;

    public AgentLoop(LlmClient client, List<AgentTool> tools) {
        this.client = client;
        this.tools = List.copyOf(tools);
    }

    public void run(List<Message> messages) throws IOException, InterruptedException {
        for (int step = 1; step <= MAX_STEPS; step++) {
            // 1. 请求模型并保存原始回复，后续回填工具结果时才能对齐调用 ID。
            AssistantMessage reply = client.chat(List.copyOf(messages), tools);
            messages.add(reply);

            // 2. 没有工具调用时，说明模型已产出最终回答，结束循环。
            if (reply.toolCalls().isEmpty()) {
                return;
            }
            if (step == MAX_STEPS) {
                throw new IllegalStateException("达到模型调用上限 " + MAX_STEPS + "，停止执行");
            }

            // 3. 按顺序执行所有工具调用，把正常输出或错误信息统一回填给模型。
            List<ToolResult> results = new ArrayList<>();
            for (ToolCall call : reply.toolCalls()) {
                results.add(execute(call));
            }
            messages.add(new ToolResults(results));
        }
    }

    private ToolResult execute(ToolCall call) {
        for (AgentTool tool : tools) {
            if (tool.name().equals(call.name())) {
                try {
                    return new ToolResult(call.id(), tool.execute(call.input()), false);
                } catch (IllegalArgumentException | IOException e) {
                    return new ToolResult(call.id(), "工具执行失败：" + e.getMessage(), true);
                }
            }
        }
        return new ToolResult(call.id(), "未知工具：" + call.name(), true);
    }
}
