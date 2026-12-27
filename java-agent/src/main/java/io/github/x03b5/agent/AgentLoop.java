package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

public class AgentLoop {
    static final int MAX_STEPS = 12;
    private final LlmClient client;
    private final List<AgentTool> tools;
    private final ToolApprover approver;
    private final Set<String> sessionApproved = new HashSet<>();

    public AgentLoop(LlmClient client, List<AgentTool> tools) {
        this(client, tools, ToolApprover.DENY_ALL);
    }

    public AgentLoop(LlmClient client, List<AgentTool> tools, ToolApprover approver) {
        this.client = client;
        this.tools = List.copyOf(tools);
        this.approver = approver == null ? ToolApprover.DENY_ALL : approver;
    }

    public void run(List<Message> messages) throws IOException, InterruptedException {
        run(messages, null);
    }

    public void run(List<Message> messages, Consumer<String> onText) throws IOException, InterruptedException {
        for (int step = 1; step <= MAX_STEPS; step++) {
            // 1. 保留模型的原始决策，下一次请求才知道工具结果对应哪次调用。
            var snapshot = List.copyOf(messages);
            AssistantMessage reply = onText == null ? client.chat(snapshot, tools)
                    : client.stream(snapshot, tools, onText);
            messages.add(reply);

            // 2. 只有模型不再要求调用工具时，才得到最终回答。
            if (reply.toolCalls().isEmpty()) {
                return;
            }
            if (step == MAX_STEPS) {
                throw new IllegalStateException("达到模型调用上限 " + MAX_STEPS + "，停止执行");
            }

            // 3. 按调用顺序执行，回填结果。下一轮由模型决定是否继续。
            List<ToolResult> results = new ArrayList<>();
            for (ToolCall call : reply.toolCalls()) {
                results.add(execute(call));
            }
            messages.add(new ToolResults(results));
        }
    }

    void clearSessionApprovals() {
        sessionApproved.clear();
    }

    private ToolResult execute(ToolCall call) {
        for (AgentTool tool : tools) {
            if (tool.name().equals(call.name())) {
                if (tool.risk() != ToolRisk.READ_ONLY && !sessionApproved.contains(tool.name())) {
                    var request = new ApprovalRequest(
                            tool.name(), tool.risk(), tool.approvalSummary(call.input()), call.input());
                    ApprovalDecision decision = approver.approve(request);
                    if (decision == null || decision == ApprovalDecision.DENY) {
                        return new ToolResult(call.id(), "用户拒绝了本次工具调用（" + call.name() + "）", true);
                    }
                    if (decision == ApprovalDecision.ALLOW_SESSION) {
                        sessionApproved.add(tool.name());
                    }
                }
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
