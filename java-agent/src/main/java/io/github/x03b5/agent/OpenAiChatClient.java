package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIException;
import com.openai.helpers.ChatCompletionAccumulator;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.*;
import com.openai.models.completions.CompletionUsage;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 基于官方 {@code com.openai:openai-java} SDK 的 Chat Completions 客户端。
 */
public final class OpenAiChatClient implements LlmClient {
    private final OpenAIClient client;
    private final String model;

    public OpenAiChatClient(URI baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, SdkSupport.DEFAULT_TIMEOUT, SdkSupport.DEFAULT_MAX_RETRIES);
    }

    public OpenAiChatClient(URI baseUrl, String apiKey, String model, Duration timeout, int maxRetries) {
        Objects.requireNonNull(baseUrl, "baseUrl 不能为空");
        this.model = SdkSupport.requireModel(model);
        this.client = OpenAIOkHttpClient.builder()
                .baseUrl(normalizeBaseUrl(baseUrl))
                .apiKey(SdkSupport.effectiveApiKey(apiKey))
                .timeout(SdkSupport.validTimeout(timeout))
                .maxRetries(SdkSupport.validMaxRetries(maxRetries))
                .build();
    }

    @Override
    public AssistantMessage chat(List<Message> messages, List<AgentTool> tools) throws IOException {
        long start = System.nanoTime();
        try {
            ChatCompletion completion = client.chat().completions().create(buildParams(messages, tools, false));
            return toAssistantMessage(completion, elapsedMs(start));
        } catch (OpenAIException e) {
            throw SdkSupport.translateOpenAiError(e);
        }
    }

    @Override
    public AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException {
        long start = System.nanoTime();
        var accumulator = ChatCompletionAccumulator.create();
        try (StreamResponse<ChatCompletionChunk> stream =
                     client.chat().completions().createStreaming(buildParams(messages, tools, true))) {
            stream.stream().forEach(chunk -> {
                accumulator.accumulate(chunk);
                for (var choice : chunk.choices().orElse(List.of())) {
                    choice.delta()
                            .flatMap(ChatCompletionChunk.Choice.Delta::content)
                            .filter(s -> !s.isEmpty())
                            .ifPresent(onText);
                }
            });
            return toAssistantMessage(accumulator.chatCompletion(), elapsedMs(start));
        } catch (OpenAIException e) {
            throw SdkSupport.translateOpenAiError(e);
        } catch (IllegalStateException e) {
            throw new IOException("Chat 流式响应未正常结束：" + e.getMessage(), e);
        }
    }

    private ChatCompletionCreateParams buildParams(List<Message> messages, List<AgentTool> tools, boolean stream)
            throws IOException {
        var params = ChatCompletionCreateParams.builder().model(model);
        if (stream) {
            params.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        }
        for (Message message : messages) {
            switch (message) {
                case SystemMessage(String text) -> params.addSystemMessage(text);
                case UserMessage(String text) -> params.addUserMessage(text);
                case AssistantMessage(String text, List<ToolCall> calls, Replay replay, Usage _, long _) -> {
                    if (replay instanceof ChatReplay(ChatCompletionMessage raw)) {
                        params.addMessage(raw);
                    } else {
                        var assistant = ChatCompletionAssistantMessageParam.builder();
                        if (!text.isEmpty()) {
                            assistant.content(text);
                        }
                        for (ToolCall call : calls) {
                            var fn = ChatCompletionMessageFunctionToolCall.Function.builder()
                                    .name(call.name())
                                    .arguments(SdkSupport.JSON.writeValueAsString(call.input()))
                                    .build();
                            assistant.addToolCall(ChatCompletionMessageFunctionToolCall.builder()
                                    .id(call.id())
                                    .function(fn)
                                    .build());
                        }
                        params.addMessage(assistant.build());
                    }
                }
                case ToolResults(List<ToolResult> results) -> {
                    for (ToolResult result : results) {
                        params.addMessage(ChatCompletionToolMessageParam.builder()
                                .toolCallId(result.toolUseId())
                                .content(result.content())
                                .build());
                    }
                }
            }
        }
        for (AgentTool tool : tools) {
            params.addFunctionTool(FunctionDefinition.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .parameters(toFunctionParameters(tool))
                    .build());
        }
        return params.build();
    }

    private static FunctionParameters toFunctionParameters(AgentTool tool) {
        JsonNode schema = tool.rawInputSchema();
        if (schema == null || !schema.isObject()) {
            schema = io.github.x03b5.agent.dto.ToolSchema.emptyObjectNode();
        }
        var builder = FunctionParameters.builder();
        for (var entry : schema.properties()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.fromJsonNode(entry.getValue()));
        }
        return builder.build();
    }

    private static AssistantMessage toAssistantMessage(ChatCompletion completion, long durationMs) throws IOException {
        List<ChatCompletion.Choice> choices = completion.choices().orElse(List.of());
        if (choices.isEmpty()) {
            throw new IOException("Chat 响应缺少 choices");
        }
        ChatCompletion.Choice first = choices.getFirst();
        if (first.finishReason().isPresent()) {
            ChatCompletion.Choice.FinishReason reason = first.finishReason().get();
            if (ChatCompletion.Choice.FinishReason.LENGTH.equals(reason)
                    || ChatCompletion.Choice.FinishReason.CONTENT_FILTER.equals(reason)) {
                throw new IOException("模型回复未正常完成，finish_reason=" + reason);
            }
        }
        ChatCompletionMessage message = first.message()
                .orElseThrow(() -> new IOException("Chat 响应缺少 message"));
        String text = message.content().orElse("");
        List<ToolCall> calls = new ArrayList<>();
        for (ChatCompletionMessageToolCall call : message.toolCalls().orElse(List.of())) {
            if (call.isFunction()) {
                var fnCall = call.asFunction();
                var fn = fnCall.function().orElseThrow(() -> new IOException("工具调用缺少 function 字段"));
                calls.add(ToolCall.fromJson(
                        fnCall.id().orElse(""),
                        fn.name().orElse(""),
                        fn.arguments().orElse(null)));
            }
        }
        Usage usage = completion.usage().map(OpenAiChatClient::toUsage).orElse(Usage.ZERO);
        return new AssistantMessage(text, calls, new ChatReplay(message), usage, durationMs);
    }

    private static Usage toUsage(CompletionUsage u) {
        long in = u.promptTokens().orElse(0L);
        long out = u.completionTokens().orElse(0L);
        long total = u.totalTokens().orElse(in + out);
        return new Usage(in, out, total > 0 ? total : in + out);
    }

    static String normalizeBaseUrl(URI uri) {
        String text = uri.toString().replaceFirst("/+$", "");
        String path = uri.getPath();
        if (path == null || path.replace("/", "").isEmpty()) {
            return text + "/v1";
        }
        if (text.endsWith("/chat/completions")) {
            text = text.substring(0, text.length() - "/chat/completions".length()).replaceFirst("/+$", "");
        }
        return text;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private record ChatReplay(ChatCompletionMessage raw) implements Replay {
    }
}
