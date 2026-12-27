package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 上下文窗口 Token 估算与按轮次边界安全的上下文压缩器。
 *
 * <p>核心约束：
 * <ul>
 *   <li>绝不拆散 {@code AssistantMessage(toolCalls)} 与紧随其后的 {@code ToolResults}；</li>
 *   <li>完整保留最近 {@code keepRecentTurns} 轮原始对话；</li>
 *   <li>优先调用无工具的 LLM 生成中文摘要，失败或返回空白时自动降级为确定性提取摘要。</li>
 * </ul>
 */
public final class ContextCompactor {
    public static final int DEFAULT_MAX_CONTEXT_TOKENS = 32_000;
    public static final double DEFAULT_THRESHOLD_RATIO = 0.75;
    public static final int DEFAULT_KEEP_RECENT_TURNS = 2;
    public static final String SUMMARY_PREFIX = "[历史对话压缩摘要]";
    static final String SUMMARY_ACK = "已了解上述历史摘要，请继续。";

    private static final int MESSAGE_OVERHEAD_TOKENS = 4;
    private static final int TRANSCRIPT_FIELD_LIMIT = 600;
    private static final String SUMMARY_SYSTEM_PROMPT = """
            你负责将较早的编程助手对话历史压缩为精炼的中文上下文摘要。
            请保留以下关键信息，剔除冗长的中间日志与重复输出：
            1. 用户的核心目标与约束条件；
            2. 已确认的关键结论与技术决策；
            3. 已读取、创建、修改或被拒绝修改的文件路径及要点；
            4. 尚未完成的待办事项或遗留问题。
            直接输出简明条目摘要，控制在 300 字以内，不要寒暄。""";

    private final int maxContextTokens;
    private final double thresholdRatio;
    private final int keepRecentTurns;

    public ContextCompactor() {
        this(DEFAULT_MAX_CONTEXT_TOKENS, DEFAULT_THRESHOLD_RATIO, DEFAULT_KEEP_RECENT_TURNS);
    }

    public ContextCompactor(int maxContextTokens) {
        this(maxContextTokens, DEFAULT_THRESHOLD_RATIO, DEFAULT_KEEP_RECENT_TURNS);
    }

    public ContextCompactor(int maxContextTokens, double thresholdRatio, int keepRecentTurns) {
        if (maxContextTokens < 1) {
            throw new IllegalArgumentException("maxContextTokens 必须大于等于 1");
        }
        if (thresholdRatio <= 0.0 || thresholdRatio > 1.0) {
            throw new IllegalArgumentException("thresholdRatio 必须在 (0, 1] 范围内");
        }
        if (keepRecentTurns < 1) {
            throw new IllegalArgumentException("keepRecentTurns 必须大于等于 1");
        }
        this.maxContextTokens = maxContextTokens;
        this.thresholdRatio = thresholdRatio;
        this.keepRecentTurns = keepRecentTurns;
    }

    public int maxContextTokens() {
        return maxContextTokens;
    }

    public int thresholdTokens() {
        return Math.max(1, (int) Math.floor(maxContextTokens * thresholdRatio));
    }

    public int keepRecentTurns() {
        return keepRecentTurns;
    }

    public ContextStats stats(List<Message> messages, int compactions) {
        return new ContextStats(
                messages.size(),
                estimateTokens(messages),
                maxContextTokens,
                thresholdTokens(),
                Math.max(0, compactions));
    }

    public boolean shouldAutoCompact(List<Message> messages) {
        if (estimateTokens(messages) < thresholdTokens()) {
            return false;
        }
        return groupTurns(nonSystemMessages(messages)).size() > keepRecentTurns;
    }

    /**
     * 确定性、零依赖 Token 估算：每条消息固定开销 + 按 UTF-8 字节数 {@code (bytes + 2) / 3} 估算
     *（英文约 3 字符/token，中文约 1 汉字/token）。
     */
    public static int estimateTokens(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (Message message : messages) {
            total += estimateTokens(message);
        }
        return total;
    }

    public static int estimateTokens(Message message) {
        if (message == null) {
            return 0;
        }
        return switch (message) {
            case SystemMessage(String text) -> MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(text);
            case UserMessage(String text) -> MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(text);
            case AssistantMessage(String text, List<ToolCall> calls, Replay _, Usage _, long _) -> {
                int sum = MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(text);
                for (ToolCall call : calls) {
                    sum += MESSAGE_OVERHEAD_TOKENS
                            + estimateTextTokens(call.name())
                            + estimateTextTokens(call.input() == null ? "" : call.input().toString());
                }
                yield sum;
            }
            case ToolResults(List<ToolResult> results) -> {
                int sum = MESSAGE_OVERHEAD_TOKENS;
                for (ToolResult result : results) {
                    sum += MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(result.content());
                }
                yield sum;
            }
        };
    }

    static int estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int utf8Bytes = text.getBytes(StandardCharsets.UTF_8).length;
        return Math.max(1, (utf8Bytes + 2) / 3);
    }

    CompactionOutcome compact(List<Message> messages, LlmClient client) throws InterruptedException {
        int beforeMessages = messages.size();
        int beforeTokens = estimateTokens(messages);

        List<Message> systemMessages = new ArrayList<>();
        List<Message> body = new ArrayList<>();
        for (Message message : messages) {
            if (message instanceof SystemMessage) {
                systemMessages.add(message);
            } else {
                body.add(message);
            }
        }

        List<List<Message>> turns = groupTurns(body);
        if (turns.size() <= keepRecentTurns) {
            return new CompactionOutcome(
                    List.copyOf(messages),
                    new CompactionResult(false, beforeMessages, beforeMessages, beforeTokens, beforeTokens, ""),
                    null,
                    0L);
        }

        int splitIndex = turns.size() - keepRecentTurns;
        List<List<Message>> olderTurns = turns.subList(0, splitIndex);
        List<List<Message>> recentTurns = turns.subList(splitIndex, turns.size());

        SummaryAttempt attempt = summarize(olderTurns, client);
        List<Message> compacted = new ArrayList<>(systemMessages);
        compacted.add(new UserMessage(SUMMARY_PREFIX + "\n" + attempt.summary()));
        compacted.add(new AssistantMessage(SUMMARY_ACK));
        for (List<Message> turn : recentTurns) {
            compacted.addAll(turn);
        }

        int afterMessages = compacted.size();
        int afterTokens = estimateTokens(compacted);
        return new CompactionOutcome(
                List.copyOf(compacted),
                new CompactionResult(true, beforeMessages, afterMessages, beforeTokens, afterTokens, attempt.summary()),
                attempt.usage(),
                attempt.durationMs());
    }

    /**
     * 按 UserMessage 划分原子轮次，确保工具调用与对应 ToolResults 永远处于同一轮内不被拆散。
     */
    static List<List<Message>> groupTurns(List<Message> nonSystemMessages) {
        List<List<Message>> turns = new ArrayList<>();
        List<Message> current = null;
        for (Message message : nonSystemMessages) {
            if (message instanceof UserMessage || current == null) {
                current = new ArrayList<>();
                turns.add(current);
            }
            current.add(message);
        }
        return turns;
    }

    private static List<Message> nonSystemMessages(List<Message> messages) {
        List<Message> result = new ArrayList<>();
        for (Message message : messages) {
            if (!(message instanceof SystemMessage)) {
                result.add(message);
            }
        }
        return result;
    }

    private SummaryAttempt summarize(List<List<Message>> olderTurns, LlmClient client) throws InterruptedException {
        if (client != null) {
            String transcript = renderTranscript(olderTurns);
            List<Message> prompt = List.of(
                    new SystemMessage(SUMMARY_SYSTEM_PROMPT),
                    new UserMessage("请压缩以下较早的对话记录：\n\n" + transcript));
            long startNanos = System.nanoTime();
            try {
                AssistantMessage reply = client.chat(prompt, List.of());
                long measuredMs = (System.nanoTime() - startNanos) / 1_000_000;
                long durationMs = reply.durationMs() > 0 ? reply.durationMs() : measuredMs;
                if (reply.message() != null && !reply.message().isBlank()) {
                    return new SummaryAttempt(reply.message().trim(), reply.usage(), durationMs);
                }
            } catch (IOException | RuntimeException ignored) {
                // 主摘要通道失败时无缝降级为确定性提取摘要，绝不中断会话
            }
        }
        return new SummaryAttempt(extractiveSummary(olderTurns), null, 0L);
    }

    static String renderTranscript(List<List<Message>> turns) {
        var sb = new StringBuilder();
        for (int i = 0; i < turns.size(); i++) {
            sb.append("### 第 ").append(i + 1).append(" 轮\n");
            for (Message message : turns.get(i)) {
                switch (message) {
                    case SystemMessage(String text) ->
                            sb.append("系统: ").append(truncate(text, TRANSCRIPT_FIELD_LIMIT)).append('\n');
                    case UserMessage(String text) ->
                            sb.append("用户: ").append(truncate(text, TRANSCRIPT_FIELD_LIMIT)).append('\n');
                    case AssistantMessage(String text, List<ToolCall> calls, Replay _, Usage _, long _) -> {
                        if (!text.isBlank()) {
                            sb.append("助手: ").append(truncate(text, TRANSCRIPT_FIELD_LIMIT)).append('\n');
                        }
                        for (ToolCall call : calls) {
                            sb.append("调用工具 ").append(call.name()).append('(')
                                    .append(truncate(call.input() == null ? "{}" : call.input().toString(), 200))
                                    .append(")\n");
                        }
                    }
                    case ToolResults(List<ToolResult> results) -> {
                        for (ToolResult result : results) {
                            sb.append(result.error() ? "工具错误: " : "工具结果: ")
                                    .append(truncate(result.content(), 240)).append('\n');
                        }
                    }
                }
            }
        }
        return sb.toString().trim();
    }

    static String extractiveSummary(List<List<Message>> turns) {
        var sb = new StringBuilder("（自动提取摘要）\n");
        for (int i = 0; i < turns.size(); i++) {
            List<Message> turn = turns.get(i);
            String userText = "";
            List<String> toolNames = new ArrayList<>();
            String finalAssistant = "";
            for (Message message : turn) {
                switch (message) {
                    case UserMessage(String text) -> userText = text;
                    case AssistantMessage(String text, List<ToolCall> calls, Replay _, Usage _, long _) -> {
                        for (ToolCall call : calls) {
                            if (!toolNames.contains(call.name())) {
                                toolNames.add(call.name());
                            }
                        }
                        if (!text.isBlank()) {
                            finalAssistant = text;
                        }
                    }
                    case ToolResults _, SystemMessage _ -> {
                    }
                }
            }
            sb.append("- 第 ").append(i + 1).append(" 轮：");
            if (!userText.isBlank()) {
                sb.append("用户「").append(truncate(singleLine(userText), 140)).append("」");
            }
            if (!toolNames.isEmpty()) {
                sb.append("；工具[").append(String.join(", ", toolNames)).append("]");
            }
            if (!finalAssistant.isBlank()) {
                sb.append("；结论「").append(truncate(singleLine(finalAssistant), 180)).append("」");
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private static String singleLine(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...(截断)";
    }

    private record SummaryAttempt(String summary, Usage usage, long durationMs) {
    }

    record CompactionOutcome(
            List<Message> messages,
            CompactionResult result,
            Usage summaryUsage,
            long summaryDurationMs) {
    }
}
