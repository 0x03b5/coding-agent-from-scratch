package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

// 一个 Agent 实例对应一个串行、内存中的对话。
public class Agent {
    private static final Message SYSTEM = new Message.SystemMessage("""
            你是一个编程助手，可以使用工作目录内的文件与 Shell 工具完成任务：
            - 只读工具（runtime_version、list_files、read_file）会自动执行；
            - 写入与命令工具（write_file、edit_file、shell）需要用户审批后才会执行；
            - 所有文件操作均限制在当前工作目录内，禁止访问目录外路径。
            请优先阅读相关文件再修改；若某次工具调用被用户拒绝，请尊重用户的决定并调整方案或说明情况。""");
    private final AgentLoop loop;
    private List<Message> history = List.of(SYSTEM);

    public Agent(LlmClient client, List<AgentTool> tools) {
        this(client, tools, ToolApprover.DENY_ALL);
    }

    public Agent(LlmClient client, List<AgentTool> tools, ToolApprover approver) {
        this.loop = new AgentLoop(client, tools, approver);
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
        loop.clearSessionApprovals();
    }
}
