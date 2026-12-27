package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.time.Instant;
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
    private final AuditLogger auditLogger;
    private final Set<String> sessionApproved = new HashSet<>();

    public AgentLoop(LlmClient client, List<AgentTool> tools) {
        this(client, tools, ToolApprover.DENY_ALL, AuditLogger.NOOP);
    }

    public AgentLoop(LlmClient client, List<AgentTool> tools, ToolApprover approver) {
        this(client, tools, approver, AuditLogger.NOOP);
    }

    public AgentLoop(LlmClient client, List<AgentTool> tools, ToolApprover approver, AuditLogger auditLogger) {
        this.client = client;
        this.tools = List.copyOf(tools);
        this.approver = approver == null ? ToolApprover.DENY_ALL : approver;
        this.auditLogger = auditLogger == null ? AuditLogger.NOOP : auditLogger;
    }

    public void run(List<Message> messages) throws IOException, InterruptedException {
        run(messages, null);
    }

    public void run(List<Message> messages, Consumer<String> onText) throws IOException, InterruptedException {
        run(messages, onText, SessionUsage.ZERO);
    }

    SessionUsage run(List<Message> messages, Consumer<String> onText, SessionUsage initialUsage)
            throws IOException, InterruptedException {
        SessionUsage usage = initialUsage == null ? SessionUsage.ZERO : initialUsage;
        for (int step = 1; step <= MAX_STEPS; step++) {
            // 1. 保留模型的原始决策，下一次请求才知道工具结果对应哪次调用。
            var snapshot = List.copyOf(messages);
            long startNanos = System.nanoTime();
            AssistantMessage reply = onText == null ? client.chat(snapshot, tools)
                    : client.stream(snapshot, tools, onText);
            long measuredMs = (System.nanoTime() - startNanos) / 1_000_000;
            long durationMs = reply.durationMs() > 0 ? reply.durationMs() : measuredMs;
            usage = usage.record(reply.usage(), durationMs);
            messages.add(reply);

            // 2. 只有模型不再要求调用工具时，才得到最终回答。
            if (reply.toolCalls().isEmpty()) {
                return usage;
            }
            if (step == MAX_STEPS) {
                throw new IllegalStateException("达到模型调用上限 " + MAX_STEPS + "，停止执行");
            }

            // 3. 按调用顺序执行，回填结果并记录审计事件。下一轮由模型决定是否继续。
            List<ToolResult> results = new ArrayList<>();
            for (ToolCall call : reply.toolCalls()) {
                results.add(execute(call));
            }
            messages.add(new ToolResults(results));
        }
        return usage;
    }

    void clearSessionApprovals() {
        sessionApproved.clear();
    }

    private ToolResult execute(ToolCall call) {
        for (AgentTool tool : tools) {
            if (tool.name().equals(call.name())) {
                String summary = tool.approvalSummary(call.input());
                ApprovalDecision decision;
                if (tool.risk() == ToolRisk.READ_ONLY) {
                    decision = ApprovalDecision.ALLOW_ONCE;
                } else if (sessionApproved.contains(tool.name())) {
                    decision = ApprovalDecision.ALLOW_SESSION;
                } else {
                    var request = new ApprovalRequest(tool.name(), tool.risk(), summary, call.input());
                    ApprovalDecision answer = approver.approve(request);
                    decision = answer == null ? ApprovalDecision.DENY : answer;
                    if (decision == ApprovalDecision.DENY) {
                        auditLogger.log(new AuditEvent(
                                Instant.now().toString(), tool.name(), tool.risk(),
                                ApprovalDecision.DENY, 0, true, summary));
                        return new ToolResult(call.id(), "用户拒绝了本次工具调用（" + call.name() + "）", true);
                    }
                    if (decision == ApprovalDecision.ALLOW_SESSION) {
                        sessionApproved.add(tool.name());
                    }
                }

                long startNanos = System.nanoTime();
                try {
                    String output = tool.execute(call.input());
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
                    auditLogger.log(new AuditEvent(
                            Instant.now().toString(), tool.name(), tool.risk(),
                            decision, elapsedMs, false, summary));
                    return new ToolResult(call.id(), output, false);
                } catch (IllegalArgumentException | IOException e) {
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
                    auditLogger.log(new AuditEvent(
                            Instant.now().toString(), tool.name(), tool.risk(),
                            decision, elapsedMs, true, summary + " [失败: " + e.getMessage() + "]"));
                    return new ToolResult(call.id(), "工具执行失败：" + e.getMessage(), true);
                }
            }
        }
        auditLogger.log(new AuditEvent(
                Instant.now().toString(), call.name(), ToolRisk.READ_ONLY,
                ApprovalDecision.DENY, 0, true, "未知工具：" + call.name()));
        return new ToolResult(call.id(), "未知工具：" + call.name(), true);
    }
}
