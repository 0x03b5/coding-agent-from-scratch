package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.List;

public sealed interface Message {

    String USER_ROLE = "user";
    String SYSTEM_ROLE = "system";
    String ASSISTANT_ROLE = "assistant";
    String TOOL_ROLE = "tool";

    record SystemMessage(String message) implements Message {
    }

    record UserMessage(String message) implements Message {
    }

    /** 由各协议客户端私有实现。内部消息只保存回放信息，不依赖具体协议类型。 */
    interface Replay {
    }

    // replay 保存供应商要求下一轮原样带回的字段，不作为可见文本打印。
    record AssistantMessage(String message, List<ToolCall> toolCalls, Replay replay, Usage usage, long durationMs)
            implements Message {
        public AssistantMessage {
            message = message == null ? "" : message;
            toolCalls = List.copyOf(toolCalls);
            usage = usage == null ? Usage.ZERO : usage;
            durationMs = Math.max(0, durationMs);
        }

        public AssistantMessage(String message) {
            this(message, List.of(), null, Usage.ZERO, 0);
        }

        public AssistantMessage(String message, List<ToolCall> toolCalls) {
            this(message, toolCalls, null, Usage.ZERO, 0);
        }

        public AssistantMessage(String message, List<ToolCall> toolCalls, Replay replay) {
            this(message, toolCalls, replay, Usage.ZERO, 0);
        }

        @NotNull
        @Override
        public String toString() {
            return "AssistantMessage[message=" + message + ", toolCalls=" + toolCalls + "]";
        }
    }

    record ToolCall(String id, String name, JsonNode input) {
        // 函数参数必须恰好是一个完整的 JSON 对象，不能接受拼接出的第二段 JSON。
        private static final ObjectReader ARGUMENTS = new ObjectMapper().readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

        /**
         * 解析采用字符串编码的函数参数。
         * @param id 关联工具执行结果的调用 ID
         * @param name 工具名
         * @param arguments 以字符串传输的 JSON 对象
         * @return 经过结构校验的调用
         * @throws IOException 缺少参数、JSON 无效或调用信息不完整
         */
        public static ToolCall fromJson(String id, String name, String arguments) throws IOException {
            if (arguments == null) throw new IOException("模型未返回函数参数");
            return from(id, name, ARGUMENTS.readValue(arguments));
        }

        /**
         * 校验公共字段，具体参数语义仍由工具在执行前校验。
         * @param id 调用 ID
         * @param name 工具名
         * @param input 已解析的动态参数对象
         * @return 可交给 Agent Loop 的工具调用
         * @throws IOException 调用 ID 或名称为空，或参数不是对象
         */
        public static ToolCall from(String id, String name, JsonNode input) throws IOException {
            if (id == null || id.isBlank() || name == null || name.isBlank() || input == null || !input.isObject()) {
                throw new IOException("模型返回了不完整的工具调用");
            }
            return new ToolCall(id, name, input);
        }
    }

    record ToolResult(String toolUseId, String content, boolean error) {
    }

    // Anthropic 要求同一轮的所有工具结果放在一条 user 消息中。
    record ToolResults(List<ToolResult> results) implements Message {
        public ToolResults {
            results = List.copyOf(results);
        }
    }
}
