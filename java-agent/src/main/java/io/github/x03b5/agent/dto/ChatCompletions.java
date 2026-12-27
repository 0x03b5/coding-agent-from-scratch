package io.github.x03b5.agent.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.x03b5.agent.Message;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * OpenAI 兼容 POST /v1/chat/completions。使用 Bearer 认证，文本与客户端函数工具共用同一历史。
 * 字段覆盖当前客户端的请求、普通响应与流式分片，未使用的供应商元数据由 Jackson 忽略。
 * @see <a href="https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create">Chat Completions</a>
 */
public final class ChatCompletions {
    private ChatCompletions() {}

    /** 兼容服务专用的推理字段，只在本协议内回放。 */
    private record Reasoning(String content) implements Replay {}

    /**
     * Chat Completions 请求体。
     * @param model 必填，服务端模型标识
     * @param messages 必填，按时间顺序重放的 system、user、assistant 和 tool 消息
     * @param tools 可选，当前可用函数；空列表不发送
     * @param stream true 返回 SSE，false 返回一个完整 JSON 对象
     */
    public record Request(String model, List<ChatMessage> messages,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Tool> tools, boolean stream) {
        /**
         * 将一次模型请求所需的完整对话和工具转换成协议对象，不发起网络请求。
         * @param model 本次使用的模型名
         * @param messages 按时间排列的内部消息，包括历史工具调用和结果
         * @param tools 当前注册的工具，未注册时传空列表
         * @param stream 是否请求 SSE 增量
         * @return 可以直接交给 Jackson 序列化的请求
         */
        public static Request from(String model, List<Message> messages, List<AgentTool> tools, boolean stream) {
            var history = new ArrayList<ChatMessage>();
            for (Message message : messages) {
                history.addAll(ChatMessage.from(message));
            }
            return new Request(model, List.copyOf(history), tools.stream().map(Tool::from).toList(), stream);
        }
    }

    /**
     * 请求历史和普通响应共用的文本消息。本项目只处理单条文本，不接收多模态输入。
     * @param role 必填，system 为指令，user 为提问，assistant 为模型，tool 为执行结果
     * @param content 文本；assistant 仅请求调用工具时可为空，tool 时是执行结果
     * @param toolCalls 对应 tool_calls，仅 assistant 可发起；一次可有多个调用
     * @param toolCallId 对应 tool_call_id，仅 tool 消息必填，引用上一步 Call.id
     * @param reasoningContent 兼容服务的 reasoning_content 扩展，按需回传，不显示给用户
     */
    public record ChatMessage(String role, String content,
                              @JsonProperty("tool_calls") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Call> toolCalls,
                              @JsonProperty("tool_call_id") String toolCallId,
                              @JsonProperty("reasoning_content") String reasoningContent) {
        /** 一条内部 ToolResults 对应多条 role=tool 消息，其余消息一一对应。 */
        private static List<ChatMessage> from(Message message) {
            return switch (message) {
                case SystemMessage(var content) -> List.of(system(content));
                case UserMessage(var content) -> List.of(user(content));
                case AssistantMessage m -> List.of(assistant(m));
                case ToolResults(var results) -> results.stream().map(ChatMessage::tool).toList();
            };
        }

        /** 创建只含指令的 system 消息。 */
        private static ChatMessage system(String content) {
            return new ChatMessage(Message.SYSTEM_ROLE, content, null, null, null);
        }

        /** 创建用户提问。 */
        private static ChatMessage user(String content) {
            return new ChatMessage(Message.USER_ROLE, content, null, null, null);
        }

        /** 回传助手文字、工具请求以及兼容服务所需的推理字段。 */
        private static ChatMessage assistant(AssistantMessage message) {
            var calls = message.toolCalls().stream().map(Call::from).toList();
            String reasoning = message.replay() instanceof Reasoning r ? r.content() : null;
            return new ChatMessage(Message.ASSISTANT_ROLE, message.message(), calls, null, reasoning);
        }

        /** 每个执行结果独占一条消息，以 tool_call_id 关联原调用。 */
        private static ChatMessage tool(ToolResult result) {
            return new ChatMessage(Message.TOOL_ROLE, result.content(), null, result.toolUseId(), null);
        }

        /** 与流式组装共用同一套停止原因和函数参数校验。 */
        private AssistantMessage toAssistantMessage(String finishReason) throws IOException {
            var calls = new ArrayList<ToolCall>();
            if (toolCalls != null) {
                for (Call call : toolCalls) {
                    if (call == null) throw new IOException("缺少工具调用");
                    calls.add(call.toToolCall());
                }
            }
            String text = content == null ? "" : content;
            String expected = calls.isEmpty() ? "stop" : "tool_calls";
            if (!expected.equals(finishReason) || (calls.isEmpty() && text.isBlank())) {
                throw new IOException("Chat 回复不完整，finish_reason=" + finishReason);
            }
            var replay = reasoningContent == null || reasoningContent.isEmpty() ? null : new Reasoning(reasoningContent);
            return new AssistantMessage(text, calls, replay);
        }
    }

    /**
     * 工具声明外层包装。
     * @param type 这里固定为 function
     * @param function 必填，嵌套定义；与 Responses 的扁平工具定义不同
     */
    public record Tool(String type, Definition function) {
        /** 将函数定义包在 Chat 协议要求的 function 层内。 */
        private static Tool from(AgentTool tool) {
            return new Tool("function", Definition.from(tool));
        }
    }

    /**
     * 单个函数工具的元数据与参数约束。
     * @param name 必填，注册的函数名
     * @param description 可选，模型选用工具的依据
     * @param parameters 函数输入的 JSON Schema，不是本次调用的参数值
     */
    public record Definition(String name, String description, ToolSchema parameters) {
        /** 工具声明只暴露元数据，不暴露执行逻辑。 */
        private static Definition from(AgentTool tool) {
            return new Definition(tool.name(), tool.description(), tool.inputSchema());
        }
    }

    /**
     * 模型发起的单次函数调用。
     * @param id 调用唯一标识，结果消息以 tool_call_id 引用它
     * @param type 本实现支持 function
     * @param function 函数名和完整参数字符串
     */
    public record Call(String id, String type, FunctionCall function) {
        /** 保留调用标识，将内部参数对象转为 JSON 字符串。 */
        private static Call from(ToolCall call) {
            return new Call(call.id(), "function", FunctionCall.from(call));
        }

        /** 工具请求只有在参数完整后才可执行。 */
        private ToolCall toToolCall() throws IOException {
            if (function == null) throw new IOException("缺少 function");
            return ToolCall.fromJson(id, function.name(), function.arguments());
        }
    }

    /**
     * 函数名与字符串编码的参数。
     * @param name 工具名称，流式时通常只在首片出现
     * @param arguments JSON 编码的字符串，流式时可能仅为任意一段，拼接完毕再解析
     */
    public record FunctionCall(String name, String arguments) {
        /** Chat 的 arguments 字段使用字符串而非嵌套 JSON 对象。 */
        private static FunctionCall from(ToolCall call) {
            return new FunctionCall(call.name(), call.input().toString());
        }
    }

    /**
     * Chat Completions 普通 JSON 响应。
     * @param id 服务端生成的完成 ID，不能用作调用 ID
     * @param model 实际响应的模型名
     * @param choices 候选列表，本客户端只请求并使用第一个候选
     * @param usage 可选，整次模型请求的用量
     */
    public record Response(String id, String model, List<Choice> choices, Usage usage) {
        /**
         * 校验完成状态，将供应商回复转换为 Agent Loop 使用的内部消息。
         * @return 可见文本、待执行工具调用和下一轮需要的回放数据
         * @throws IOException 响应未完成、内容为空或工具调用不合法
         */
        public AssistantMessage toAssistantMessage() throws IOException {
            if (choices == null || choices.isEmpty() || choices.getFirst() == null) {
                throw new IOException("缺少 choices");
            }
            return choices.getFirst().toAssistantMessage();
        }
    }

    /**
     * 单条完整候选回复。
     * @param index 候选编号，从 0 开始
     * @param message 完整 assistant 消息
     * @param finishReason finish_reason 为 stop 时结束，tool_calls 时执行工具，length 或 content_filter 不提交
     */
    public record Choice(Integer index, ChatMessage message, @JsonProperty("finish_reason") String finishReason) {
        /**
         * 用已完成的流构造第一个候选，和普通 JSON 回复复用相同的消息转换。
         * @param text 按序累积的可见文字
         * @param calls 按工具序号排列的完整函数调用
         * @param reasoning 兼容服务的 reasoning_content 原文
         * @param finishReason 最后一个有效的 finish_reason
         * @return 完整的候选快照
         */
        public static Choice fromStream(String text, List<Call> calls, String reasoning, String finishReason) {
            var message = new ChatMessage(Message.ASSISTANT_ROLE, text, List.copyOf(calls), null, reasoning);
            return new Choice(0, message, finishReason);
        }

        /**
         * 校验完成状态，将供应商回复转换为 Agent Loop 使用的内部消息。
         * @return 可见文本、待执行工具调用和下一轮需要的回放数据
         * @throws IOException 响应未完成、内容为空或工具调用不合法
         */
        public AssistantMessage toAssistantMessage() throws IOException {
            if (message == null) throw new IOException("缺少 assistant 消息");
            return message.toAssistantMessage(finishReason);
        }
    }

    /**
     * 一条 SSE data 帧。末尾的 [DONE] 由 SSE 读取器识别，不属于 JSON。
     * @param choices 增量候选列表，仅含用量的帧可为空
     * @param usage 请求流式用量时可能在最后一个 JSON 帧返回
     * @param error 可选，服务端报告的错误
     */
    public record Chunk(List<ChunkChoice> choices, Usage usage, ApiError error) implements StreamEvent {}

    /**
     * 流式帧中的单个候选增量。
     * @param index 候选编号，不能用来拼接不同工具调用
     * @param delta 此帧新增的字段，结束帧可为空
     * @param finishReason 对应 finish_reason，中间帧通常为 null，语义同 Choice
     */
    public record ChunkChoice(Integer index, Delta delta, @JsonProperty("finish_reason") String finishReason) {}

    /**
     * 单帧内新增的文本、推理或工具调用分片。
     * @param content 可见的文字增量，可能为空
     * @param reasoningContent 可选的 reasoning_content 增量，不传给文字回调
     * @param toolCalls 可选的 tool_calls 分片，可能交错出现
     */
    public record Delta(String content, @JsonProperty("reasoning_content") String reasoningContent,
                        @JsonProperty("tool_calls") List<CallDelta> toolCalls) {}

    /**
     * 流式响应中的单个工具调用分片。
     * @param index 本候选中第几个工具调用，跨帧拼接的键
     * @param id 首片携带的调用 ID，后续可缺省
     * @param function 可选的函数名和 arguments 增量
     */
    public record CallDelta(Integer index, String id, FunctionCall function) {}

    /**
     * Token 用量统计。
     * @param promptTokens prompt_tokens，输入量
     * @param completionTokens completion_tokens，输出量
     * @param totalTokens total_tokens，本次请求的总量
     */
    public record Usage(@JsonProperty("prompt_tokens") Integer promptTokens,
                        @JsonProperty("completion_tokens") Integer completionTokens,
                        @JsonProperty("total_tokens") Integer totalTokens) {}
}
