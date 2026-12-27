package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.RuntimeVersionTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 4 上下文 Token 估算、预算监控、按轮次边界压缩（绝不拆散 tool_call/tool_result）、
 * LLM 主摘要 + 确定性降级摘要，以及自动与手动压缩流程。
 */
class ContextCompactorTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void estimatesTokensDeterministicallyAndComputesBudgetStats() {
        List<Message> messages = List.of(
                new SystemMessage("system prompt"),
                new UserMessage("请帮我查看 README.md 文件内容"),
                new AssistantMessage("好的", List.of(
                        new ToolCall("c1", "read_file", JSON.createObjectNode().put("path", "README.md")))),
                new ToolResults(List.of(new ToolResult("c1", "1: Hello World\n2: Java 25", false))),
                new AssistantMessage("已读取完毕。"));

        int firstEstimate = ContextCompactor.estimateTokens(messages);
        int secondEstimate = ContextCompactor.estimateTokens(messages);
        assertEquals(firstEstimate, secondEstimate, "Token 估算必须完全确定");
        assertTrue(firstEstimate > 20, "估算值应包含消息开销与内容字节");

        var compactor = new ContextCompactor(100, 0.75, 2);
        ContextStats stats = compactor.stats(messages, 1);
        assertEquals(5, stats.messageCount());
        assertEquals(firstEstimate, stats.estimatedTokens());
        assertEquals(100, stats.maxContextTokens());
        assertEquals(75, stats.thresholdTokens());
        assertEquals(1, stats.compactions());
        assertTrue(stats.format().contains("已压缩 1 次"));
    }

    @Test
    void compactsOlderTurnsWithLlmSummaryWithoutSplittingToolCallsAndToolResults(@TempDir Path tempDir) throws Exception {
        var store = new SessionStore(tempDir.resolve("sessions"));
        AtomicInteger summaryCalls = new AtomicInteger();

        LlmClient client = (messages, tools) -> {
            // 摘要请求不传任何工具
            if (tools.isEmpty()) {
                summaryCalls.incrementAndGet();
                return new AssistantMessage("摘要：首轮查询了 Java 版本并核验完成。", List.of(), null, Usage.of(50, 20), 10);
            }
            long userCount = messages.stream().filter(m -> m instanceof UserMessage).count();
            boolean lastIsToolResult = messages.getLast() instanceof ToolResults;
            if (!lastIsToolResult && (userCount == 1 || userCount == 2)) {
                return new AssistantMessage("调用工具查版本", List.of(
                        new ToolCall("call-" + userCount, "runtime_version", JSON.createObjectNode())),
                        null, Usage.of(30, 10), 8);
            }
            return new AssistantMessage("第 " + userCount + " 轮回答完成", List.of(), null, Usage.of(40, 12), 9);
        };

        var compactor = new ContextCompactor(32_000, 0.75, 2);
        var agent = new Agent(
                client, List.of(new RuntimeVersionTool()), ToolApprover.DENY_ALL, AuditLogger.NOOP,
                compactor, store, "compact-test", "chat", "local/qwen4");

        // 轮次 1（含工具调用）、轮次 2（含工具调用）、轮次 3（纯文本）
        agent.send("第 1 轮：查 Java 版本");
        agent.send("第 2 轮：再查一次 Java 版本");
        // 仅 2 轮时手动压缩不执行（keepRecentTurns = 2）
        CompactionResult tooFew = agent.compact();
        assertFalse(tooFew.compacted());
        assertEquals(0, agent.compactions());

        agent.send("第 3 轮：总结现状");
        int beforeCount = agent.history().size();
        // [SYSTEM] + Turn1(4) + Turn2(4) + Turn3(2) = 11 条
        assertEquals(11, beforeCount);

        CompactionResult result = agent.compact();
        assertTrue(result.compacted());
        assertEquals(1, summaryCalls.get());
        assertEquals(1, agent.compactions());
        assertEquals(beforeCount, result.beforeMessages());
        // 压缩后：[SYSTEM] + SummaryUser + SummaryAck + Turn2(4) + Turn3(2) = 9 条
        assertEquals(9, result.afterMessages());
        assertTrue(result.summary().contains("首轮查询了 Java 版本"));

        List<Message> history = agent.history();
        assertInstanceOf(SystemMessage.class, history.get(0));
        assertInstanceOf(UserMessage.class, history.get(1));
        assertTrue(((UserMessage) history.get(1)).message().startsWith(ContextCompactor.SUMMARY_PREFIX));
        assertEquals(new AssistantMessage(ContextCompactor.SUMMARY_ACK), history.get(2));
        // 验证保留的 Turn 2 中 AssistantMessage(toolCalls) 与 ToolResults 成对完整保留，未被拆散
        assertEquals(new UserMessage("第 2 轮：再查一次 Java 版本"), history.get(3));
        AssistantMessage turn2Call = assertInstanceOf(AssistantMessage.class, history.get(4));
        assertEquals(1, turn2Call.toolCalls().size());
        ToolResults turn2Result = assertInstanceOf(ToolResults.class, history.get(5));
        assertEquals(turn2Call.toolCalls().getFirst().id(), turn2Result.results().getFirst().toolUseId());
        assertEquals(new UserMessage("第 3 轮：总结现状"), history.get(7));

        // 摘要调用的用量已计入 SessionUsage，且压缩后的会话已落盘
        SessionRecord saved = store.load("compact-test").orElseThrow();
        assertEquals(1, saved.compactions());
        assertEquals(9, saved.messages().size());
    }

    @Test
    void fallsBackToDeterministicSummaryWhenLlmSummarizationFailsOrReturnsBlank() throws Exception {
        AtomicInteger summaryAttempts = new AtomicInteger();
        LlmClient client = (messages, tools) -> {
            if (tools.isEmpty()) {
                int attempt = summaryAttempts.incrementAndGet();
                if (attempt == 1) {
                    throw new IOException("摘要服务暂时不可用");
                }
                return new AssistantMessage("   ");
            }
            return new AssistantMessage("普通回复内容 " + "x".repeat(120), List.of(), null, Usage.of(20, 10), 5);
        };

        var agent = new Agent(
                client, List.of(new RuntimeVersionTool()), ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(32_000, 0.75, 1));
        agent.send("第一轮：分析模块结构 " + "A".repeat(200));
        agent.send("第二轮：继续检查");

        // 第一次压缩：LLM 抛 IOException -> 无缝降级为确定性提取摘要
        CompactionResult first = agent.compact();
        assertTrue(first.compacted());
        assertTrue(first.summary().contains("自动提取摘要"), first.summary());
        assertTrue(first.summary().contains("第一轮：分析模块结构"), first.summary());
        assertEquals(1, agent.compactions());

        // 第三轮后再次压缩：LLM 返回空白 -> 再次降级为确定性提取摘要
        agent.send("第三轮：收尾");
        CompactionResult second = agent.compact();
        assertTrue(second.compacted());
        assertTrue(second.summary().contains("自动提取摘要"), second.summary());
        assertEquals(2, agent.compactions());
    }

    @Test
    void autoCompactsBeforeLlmCallWhenContextExceedsThreshold() throws Exception {
        AtomicInteger summaryCalls = new AtomicInteger();
        LlmClient client = (messages, tools) -> {
            if (tools.isEmpty()) {
                summaryCalls.incrementAndGet();
                return new AssistantMessage("自动压缩摘要：前几轮讨论了长文本上下文。", List.of(), null, Usage.of(40, 15), 6);
            }
            return new AssistantMessage("收到长文本：" + "B".repeat(240), List.of(), null, Usage.of(80, 40), 10);
        };

        // 故意设置较小的上下文窗口预算（threshold = 300 * 0.75 = 225 tokens），触发自动压缩
        var compactor = new ContextCompactor(300, 0.75, 2);
        var agent = new Agent(
                client, List.of(new RuntimeVersionTool()), ToolApprover.DENY_ALL, AuditLogger.NOOP, compactor);

        agent.send("第一轮长输入：" + "C".repeat(300));
        agent.send("第二轮长输入：" + "D".repeat(300));
        assertEquals(0, agent.compactions(), "轮次数未超过 keepRecentTurns 时不触发自动压缩");

        // 第三轮输入使待发送上下文超过预算且轮次数 > 2，应在调用主循环前自动压缩
        agent.send("第三轮触发自动压缩：" + "E".repeat(300));
        assertTrue(agent.compactions() >= 1, "超预算后应触发自动压缩");
        assertTrue(summaryCalls.get() >= 1);
        assertTrue(agent.history().stream().anyMatch(
                m -> m instanceof UserMessage(String text) && text.startsWith(ContextCompactor.SUMMARY_PREFIX)));
    }
}
