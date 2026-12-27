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
 * OpenAI POST /v1/responses，Bearer 认证。本客户端通过 input 重放历史，不依赖 previous_response_id。
 * 支持文本、拒答、推理条目和客户端函数；不声明托管工具或多模态能力。
 * @see <a href="https://developers.openai.com/api/reference/resources/responses/methods/create">Responses API</a>
 */
public final class Responses {
    private Responses() {}

    /** 保存有序的输出快照。优先原样回放，避免丢失推理条目或重复创建工具调用。 */
    private record Output(List<OutputItem> items) implements Replay {
        private static List<? extends InputItem> from(AssistantMessage message) {
            if (message.replay() instanceof Output output) return output.items();
            var input = new ArrayList<InputItem>();
            if (!message.message().isBlank()) input.add(TextInput.assistant(message));
            for (ToolCall call : message.toolCalls()) input.add(FunctionCall.from(call));
            return input;
        }
    }

    /**
     * Responses API 请求体。
     * @param model 目标模型 ID
     * @param instructions 可选，顶层系统指令，每次请求重新传入
     * @param input 有序的用户消息、上轮 output 条目和函数结果
     * @param tools 可选的函数列表，空列表省略
     * @param store 本项目设为 false，不要求服务端保存响应供后续检索
     * @param include 请求额外字段，reasoning.encrypted_content 用于无状态推理上下文回传
     * @param stream true 接收 SSE，false 接收完整 Response
     */
    public record Request(String model, String instructions, List<InputItem> input,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Tool> tools,
                          boolean store, List<String> include, boolean stream) {
        /**
         * 将一次模型请求所需的完整对话和工具转换成协议对象，不发起网络请求。
         * @param model 本次使用的模型名
         * @param messages 按时间排列的内部消息，包括历史工具调用和结果
         * @param tools 当前注册的工具，未注册时传空列表
         * @param stream 是否请求 SSE 增量
         * @return 可以直接交给 Jackson 序列化的请求
         */
        public static Request from(String model, List<Message> messages, List<AgentTool> tools, boolean stream) {
            String instructions = null;
            var input = new ArrayList<InputItem>();
            for (Message message : messages) {
                switch (message) {
                    case SystemMessage(var text) -> instructions = text;
                    case UserMessage user -> input.add(TextInput.user(user));
                    case AssistantMessage assistant -> input.addAll(Output.from(assistant));
                    case ToolResults(var results) -> results.stream().map(FunctionOutput::from).forEach(input::add);
                }
            }
            var definitions = tools.stream().map(Tool::from).toList();
            return new Request(model, instructions, List.copyOf(input), definitions, false,
                    List.of("reasoning.encrypted_content"), stream);
        }
    }

    /**
     * 扁平结构的函数工具声明。
     * @param type 固定为 function
     * @param name 必填，工具名直接位于本层
     * @param description 可选的工具用途
     * @param parameters 参数对象的 JSON Schema
     */
    public record Tool(String type, String name, String description, ToolSchema parameters) {
        /** Responses 的函数定义直接位于工具对象上，不再嵌套 function。 */
        private static Tool from(AgentTool tool) {
            return new Tool("function", tool.name(), tool.description(), tool.inputSchema());
        }
    }

    /** input 可混合新文本、模型的原输出条目和本地函数结果。 */
    public sealed interface InputItem permits TextInput, FunctionOutput, OutputItem {}

    /**
     * 文本简写形式的输入条目。
     * @param role user 表示新问题，assistant 可用于无原始条目的文本历史
     * @param content 文本简写，省略 type 时按 message 处理
     */
    public record TextInput(String role, String content) implements InputItem {
        /** 将用户文本转换为简写的输入条目。 */
        private static TextInput user(UserMessage message) {
            return new TextInput(Message.USER_ROLE, message.message());
        }

        /** 没有原始 output 时，用内部助手文字重建历史。 */
        private static TextInput assistant(AssistantMessage message) {
            return new TextInput(Message.ASSISTANT_ROLE, message.message());
        }
    }

    /**
     * 回传给模型的本地函数执行结果条目。
     * @param type 固定为 function_call_output
     * @param callId 对应 call_id，必须匹配 FunctionCall.callId，不能传条目 id
     * @param output 执行结果或工具错误的字符串表示
     */
    public record FunctionOutput(String type, @JsonProperty("call_id") String callId, String output) implements InputItem {
        /** 结果关联函数的 call_id，而非输出条目自身的 id。 */
        private static FunctionOutput from(ToolResult result) {
            return new FunctionOutput("function_call_output", result.toolUseId(), result.content());
        }
    }

    /** 输出由 type 区分。按原序放回后续 input，保留调用及推理状态。 */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY,
            property = "type", visible = true)
    @JsonSubTypes({
            @JsonSubTypes.Type(value = OutputMessage.class, name = "message"),
            @JsonSubTypes.Type(value = FunctionCall.class, name = "function_call"),
            @JsonSubTypes.Type(value = Reasoning.class, name = "reasoning")
    })
    public sealed interface OutputItem extends InputItem permits OutputMessage, FunctionCall, Reasoning {}

    /**
     * 模型返回的可见消息输出条目。
     * @param type 固定为 message
     * @param id 此消息条目的 ID
     * @param status 此条目的状态，整个请求以 Response.status 为准
     * @param role 输出角色 assistant
     * @param phase 某些模型的 commentary 或 final_answer 标记，回放时保留
     * @param content 按顺序出现的文本或拒答片段
     */
    public record OutputMessage(String type, String id, String status, String role, String phase,
                                List<Part> content) implements OutputItem {
        /** 只收集 message 中的文本和拒答，不展示 reasoning 的内容。 */
        private void appendTo(StringBuilder text) {
            if (content == null) return;
            for (var part : content) {
                if (part.text() != null) text.append(part.text());
                else if (part.refusal() != null) text.append(part.refusal());
            }
        }
    }

    /**
     * 消息或推理条目中的单个内容片段。
     * @param type output_text、refusal、summary_text 或 reasoning_text
     * @param text 文本或摘要，拒答时可缺省
     * @param refusal 拒答时返回给用户的说明
     * @param annotations 可选的文本标注，不同来源的标注结构不同，仅透传
     */
    public record Part(String type, String text, String refusal,
                       List<JsonNode> annotations) {}

    /**
     * 模型发起的函数调用输出条目。
     * @param type 固定为 function_call
     * @param id 本输出条目的 ID，与 call_id 不同
     * @param status 可选的条目完成状态
     * @param callId 对应 call_id，回填工具结果的关联键
     * @param name 本地注册的工具名
     * @param arguments JSON 编码的字符串，完成后再反序列化为参数对象
     */
    public record FunctionCall(String type, String id, String status, @JsonProperty("call_id") String callId,
                               String name, String arguments) implements OutputItem {
        /** 从其他来源的内部历史构造调用时不虚构服务端的条目 ID 和状态。 */
        private static FunctionCall from(ToolCall call) {
            return new FunctionCall("function_call", null, null, call.id(), call.name(), call.input().toString());
        }

        /** 以 call_id 作为内部工具调用的 ID。 */
        private ToolCall toToolCall() throws IOException {
            return ToolCall.fromJson(callId, name, arguments);
        }
    }

    /**
     * 服务端返回的推理输出条目。
     * @param type 固定为 reasoning，仅为后续请求保存，不参与可见文字拼接
     * @param id 服务端分配的推理条目 ID
     * @param status 可选的条目状态
     * @param summary 摘要片段，可能为空列表
     * @param content 可选的推理片段
     * @param encryptedContent 对应 encrypted_content，服务端返回的不可解释字符串，保持原值
     */
    public record Reasoning(String type, String id, String status, List<Part> summary, List<Part> content,
                            @JsonProperty("encrypted_content") String encryptedContent) implements OutputItem {}

    /**
     * 普通 JSON 响应及 response.completed 事件中的快照。
     * @param id 响应 ID，区别于条目 ID 和工具调用 ID
     * @param model 实际使用的模型
     * @param status 仅 completed 可提交，failed、incomplete、cancelled 等均不提交
     * @param output 有序条目，不能假定第一项是最终文本
     * @param usage 可选的用量统计
     * @param error 失败时可能出现的错误详情
     */
    public record Response(String id, String model, String status, List<OutputItem> output, Usage usage,
                           StreamEvent.ApiError error) {
        /**
         * 校验完成状态，将供应商回复转换为 Agent Loop 使用的内部消息。
         * @return 可见文本、待执行工具调用和下一轮需要的回放数据
         * @throws IOException 响应未完成、内容为空或工具调用不合法
         */
        public AssistantMessage toAssistantMessage() throws IOException {
            if (!"completed".equals(status) || output == null || error != null) {
                throw new IOException("Responses 未完成，status=" + status);
            }
            var text = new StringBuilder();
            var calls = new ArrayList<ToolCall>();
            for (var item : output) {
                switch (item) {
                    case OutputMessage message -> message.appendTo(text);
                    case FunctionCall call -> calls.add(call.toToolCall());
                    case Reasoning _ -> {}
                    case null -> throw new IOException("缺少输出条目");
                }
            }
            if (calls.isEmpty() && text.toString().isBlank()) throw new IOException("Responses 回复为空");
            return new AssistantMessage(text.toString(), calls, new Output(List.copyOf(output)));
        }
    }

    /**
     * Responses SSE 流式事件帧。
     * @param type 事件名。仅 output_text.delta 和 refusal.delta 对用户输出；以 response.completed 结束
     * @param delta 可选增量。function_call_arguments.delta 不直接执行，等完成快照中的完整 arguments
     * @param response 生命周期事件附带的快照，中间状态的 output 可为空
     * @param error 可选的服务错误，错误帧也可通过 type=error 表达
     */
    public record Event(String type, String delta, Response response, ApiError error) implements StreamEvent {}

    /**
     * Token 用量统计。
     * @param inputTokens input_tokens，输入量
     * @param outputTokens output_tokens，输出量
     * @param totalTokens total_tokens，本次总量
     */
    public record Usage(@JsonProperty("input_tokens") Integer inputTokens,
                        @JsonProperty("output_tokens") Integer outputTokens,
                        @JsonProperty("total_tokens") Integer totalTokens) {}
}
