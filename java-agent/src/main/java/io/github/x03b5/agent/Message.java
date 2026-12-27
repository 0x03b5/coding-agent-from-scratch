package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * 第一阶段内部消息模型：使用 sealed interface + record，便于 switch 模式匹配与单步调试。
 */
public sealed interface Message {

    record SystemMessage(String message) implements Message {
    }

    record UserMessage(String message) implements Message {
    }

    record AssistantMessage(String message, List<ToolCall> toolCalls) implements Message {
        public AssistantMessage {
            message = message == null ? "" : message;
            toolCalls = List.copyOf(toolCalls);
        }

        public AssistantMessage(String message) {
            this(message, List.of());
        }
    }

    record ToolCall(String id, String name, JsonNode input) {
    }

    record ToolResult(String toolUseId, String content, boolean error) {
    }

    // Anthropic Messages API 要求同一轮的所有工具结果打包在一条 user 消息中回传。
    record ToolResults(List<ToolResult> results) implements Message {
        public ToolResults {
            results = List.copyOf(results);
        }
    }
}
