package io.github.x03b5.agent.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.Message;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Anthropic POST /v1/messages。请求头为 x-api-key 和 anthropic-version: 2023-06-01。
 * 本客户端处理文本、客户端工具和需要在历史中回传的思考块。
 * @see <a href="https://platform.claude.com/docs/en/api/messages/create">Messages API</a>
 * @see <a href="https://platform.claude.com/docs/en/build-with-claude/streaming">流式事件顺序</a>
 */
public final class AnthropicMessages {
    private AnthropicMessages() {}

    /** 仅供本协议重放，避免内部 Message 依赖供应商的块类型。 */
    private record Blocks(List<Block> items) implements Replay {}

    /**
     * Anthropic Messages 请求体。
     * @param model 必填，模型标识
     * @param maxTokens 必填，max_tokens 限制本次生成的 token，和 Agent 循环次数无关
     * @param system 可选的顶层指令，不能放入 messages 作为 system 角色
     * @param messages 必填，按先后重放 user 和 assistant 消息
     * @param tools 可选，未注册工具时省略
     * @param stream true 返回 SSE，false 返回完整消息
     */
    public record Request(String model, @JsonProperty("max_tokens") int maxTokens, String system,
                          List<InputMessage> messages, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Tool> tools,
                          boolean stream) {
        /**
         * 将一次模型请求所需的完整对话和工具转换成协议对象，不发起网络请求。
         * @param model 本次使用的模型名
         * @param messages 按时间排列的内部消息，包括历史工具调用和结果
         * @param tools 当前注册的工具，未注册时传空列表
         * @param stream 是否请求 SSE 增量
         * @return 可以直接交给 Jackson 序列化的请求
         */
        public static Request from(String model, List<Message> messages, List<AgentTool> tools, boolean stream) {
            String system = null;
            var history = new ArrayList<InputMessage>();
            for (Message message : messages) {
                switch (message) {
                    case SystemMessage(var instruction) -> system = instruction;
                    case UserMessage user -> history.add(UserText.from(user));
                    case AssistantMessage assistant -> history.add(BlockMessage.assistant(assistant));
                    case ToolResults batch -> history.add(BlockMessage.results(batch));
                }
            }
            return new Request(model, 2048, system, List.copyOf(history), tools.stream().map(Tool::from).toList(), stream);
        }
    }

    /**
     * Anthropic 工具声明。
     * @param name 必填，模型在 tool_use 中引用该名称
     * @param description 可选，说明工具的使用时机
     * @param inputSchema 必填，对应 input_schema，描述工具接收的参数对象
     */
    public record Tool(String name, String description, @JsonProperty("input_schema") ToolSchema inputSchema) {
        /** 将工具的参数声明放入 input_schema 字段。 */
        private static Tool from(AgentTool tool) {
            return new Tool(tool.name(), tool.description(), tool.inputSchema());
        }
    }

    /** 请求 content 既可用字符串简写，也可用有序的内容块数组。 */
    public sealed interface InputMessage permits UserText, BlockMessage {}

    /**
     * 纯文本简写形式的用户输入消息。
     * @param role 本项目使用 user
     * @param content 用户输入的纯文本
     */
    public record UserText(String role, String content) implements InputMessage {
        /** 用户输入采用纯文本简写。 */
        private static UserText from(UserMessage message) {
            return new UserText(Message.USER_ROLE, message.message());
        }
    }

    /**
     * 由有序内容块组成的请求消息。
     * @param role assistant 表示回复，user 表示工具结果
     * @param content 完整有序内容块，同一轮的所有 tool_result 放在紧随 assistant 的一条 user 消息中
     */
    public record BlockMessage(String role, List<Block> content) implements InputMessage {
        /** 优先回放内容块及签名。没有原始内容块时，从文本和工具调用重建。 */
        private static BlockMessage assistant(AssistantMessage message) {
            if (message.replay() instanceof Blocks blocks) {
                return new BlockMessage(Message.ASSISTANT_ROLE, blocks.items());
            }
            var content = new ArrayList<Block>();
            if (!message.message().isBlank()) content.add(new Text(message.message()));
            for (ToolCall call : message.toolCalls()) content.add(ToolUse.from(call));
            return new BlockMessage(Message.ASSISTANT_ROLE, List.copyOf(content));
        }

        /** 一批结果只能合并成一条紧随助手回复的 user 消息。 */
        private static BlockMessage results(ToolResults batch) {
            var content = batch.results().stream().<Block>map(Result::from).toList();
            return new BlockMessage(Message.USER_ROLE, content);
        }
    }

    /** Jackson 用协议中的 type 选择块类型，序列化时也据此写回 type。 */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Text.class, name = "text"),
            @JsonSubTypes.Type(value = ToolUse.class, name = "tool_use"),
            @JsonSubTypes.Type(value = Result.class, name = "tool_result"),
            @JsonSubTypes.Type(value = Thinking.class, name = "thinking"),
            @JsonSubTypes.Type(value = RedactedThinking.class, name = "redacted_thinking")
    })
    public sealed interface Block permits Text, ToolUse, Result, Thinking, RedactedThinking {}

    /**
     * 文本内容块。
     * @param text 可见文本，流式起始块通常为空字符串
     */
    public record Text(String text) implements Block {}

    /**
     * 模型发起的工具调用块。
     * @param id 调用唯一标识，结果用 tool_use_id 引用
     * @param name 目标工具名
     * @param input 由各工具 schema 决定的 JSON 对象；流式起始块通常为 {}，后续才收到参数
     */
    public record ToolUse(String id, String name, JsonNode input) implements Block {
        /** Anthropic 的 input 直接使用参数对象。 */
        private static ToolUse from(ToolCall call) {
            return new ToolUse(call.id(), call.name(), call.input());
        }

        /** 转成待执行的调用，不在 DTO 内执行工具。 */
        private ToolCall toToolCall() throws IOException {
            return ToolCall.from(id, name, input);
        }
    }

    /**
     * 回传给模型的工具执行结果块。
     * @param toolUseId 必填，tool_use_id 对应上一条 ToolUse.id
     * @param content 工具结果或错误说明，本项目使用纯文本
     * @param error 对应 is_error，true 告知模型工具执行失败
     */
    public record Result(@JsonProperty("tool_use_id") String toolUseId, String content,
                         @JsonProperty("is_error") boolean error) implements Block {
        /** 保留调用 ID 及 is_error 状态，以便模型识别工具执行失败。 */
        private static Result from(ToolResult result) {
            return new Result(result.toolUseId(), result.content(), result.error());
        }
    }

    /**
     * 带签名的思考内容块。
     * @param thinking 思考块原文，仅用于历史回传，不输出至对话界面
     * @param signature 对应的服务端签名，必须与 thinking 一起原样回传
     */
    public record Thinking(String thinking, String signature) implements Block {}

    /**
     * 服务端脱敏后的加密思考块。
     * @param data 服务端隐藏的不可见内容，原序透传
     */
    public record RedactedThinking(String data) implements Block {}

    /**
     * Anthropic Messages 普通 JSON 响应。
     * @param id 消息 ID，与每个工具调用的 ID 不同
     * @param model 实际使用的模型
     * @param role 输出角色 assistant
     * @param content 有序内容块，文本和多个调用可同时出现
     * @param stopReason stop_reason 为 end_turn 时结束，tool_use 时执行工具；max_tokens 等不提交
     * @param stopSequence stop_sequence，自定义停止序列命中时才有值
     * @param usage 可选，模型 token 用量
     */
    public record Response(String id, String model, String role, List<Block> content,
                           @JsonProperty("stop_reason") String stopReason,
                           @JsonProperty("stop_sequence") String stopSequence, Usage usage) {
        /**
         * 从已经收到 message_stop 的完整内容块创建响应，复用非流式校验。
         * @param reason 最后一个有效的 stop_reason
         * @param blocks 按序组装的内容块
         * @return 只包含消息转换所需字段的快照
         */
        public static Response fromStream(String reason, List<Block> blocks) {
            return new Response(null, null, Message.ASSISTANT_ROLE, List.copyOf(blocks), reason, null, null);
        }

        /**
         * 校验完成状态，将供应商回复转换为 Agent Loop 使用的内部消息。
         * @return 可见文本、待执行工具调用和下一轮需要的回放数据
         * @throws IOException 响应未完成、内容为空或工具调用不合法
         */
        public AssistantMessage toAssistantMessage() throws IOException {
            if (!"end_turn".equals(stopReason) && !"tool_use".equals(stopReason)) {
                throw new IOException("模型未正常完成，stop_reason=" + stopReason);
            }
            if (content == null) throw new IOException("模型回复缺少 content 数组");
            var text = new StringBuilder();
            var calls = new ArrayList<ToolCall>();
            for (Block block : content) {
                switch (block) {
                    case Text(var value) when value != null -> text.append(value);
                    case ToolUse use -> calls.add(use.toToolCall());
                    case Thinking _, RedactedThinking _ -> {}
                    case Text _, Result _ -> throw new IOException("无效的 assistant 内容块");
                    case null -> throw new IOException("无效的 assistant 内容块");
                }
            }
            boolean hasTools = !calls.isEmpty();
            if ("tool_use".equals(stopReason) != hasTools || (!hasTools && text.toString().isBlank())) {
                throw new IOException("模型回复为空或与 stop_reason 不一致");
            }
            // 单个普通文本块无需重复保存；多块保留原始顺序及签名。
            var replay = !hasTools && content.size() == 1 ? null : new Blocks(List.copyOf(content));
            return new AssistantMessage(text.toString(), calls, replay);
        }
    }

    /**
     * Anthropic SSE 流式事件帧。
     * @param type message_start 开始，content_block_start/delta/stop 组装各块，message_delta 更新停止原因，
     *             message_stop 确认完成。ping 为保活，error 中止当前请求
     * @param message message_start 的初始消息，尚无完整答案
     * @param index 内容块序号，从零开始，同一块在 start 到 stop 之间使用相同序号
     * @param contentBlock content_block_start 的 content_block，声明当前块的类型和初值
     * @param delta 内容或消息增量，含义由事件类型区分
     * @param usage message_delta 可带累计输出用量，不能逐帧求和
     * @param error error 帧中的错误详情
     */
    public record Event(String type, Response message, Integer index,
                        @JsonProperty("content_block") Block contentBlock, Delta delta,
                        Usage usage, ApiError error) implements StreamEvent {}

    /**
     * 流式事件中的内容块或消息增量载荷。
     * @param type 内容增量的类型，顶层 message_delta 中可缺省
     * @param text text_delta 的可见文本片段
     * @param partialJson input_json_delta 的 partial_json，可能不是合法的独立 JSON，块结束时整体解析
     * @param thinking thinking_delta 的思考片段
     * @param signature signature_delta 的签名片段
     * @param stopReason message_delta 中的 stop_reason，须等 message_stop 后再执行工具
     */
    public record Delta(String type, String text, @JsonProperty("partial_json") String partialJson,
                        String thinking, String signature, @JsonProperty("stop_reason") String stopReason) {}

    /**
     * Token 用量统计。
     * @param inputTokens input_tokens，输入量；增量帧可缺省
     * @param outputTokens output_tokens，输出量
     */
    public record Usage(@JsonProperty("input_tokens") Integer inputTokens,
                        @JsonProperty("output_tokens") Integer outputTokens) {}
}
