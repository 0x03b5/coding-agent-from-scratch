package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIException;
import com.openai.models.responses.*;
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
 * 基于官方 {@code com.openai:openai-java} SDK 的 Responses API 客户端。
 */
public final class OpenAiResponsesClient implements LlmClient {
    private final OpenAIClient client;
    private final String model;

    public OpenAiResponsesClient(URI baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, SdkSupport.DEFAULT_TIMEOUT, SdkSupport.DEFAULT_MAX_RETRIES);
    }

    public OpenAiResponsesClient(URI baseUrl, String apiKey, String model, Duration timeout, int maxRetries) {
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
            Response response = client.responses().create(buildParams(messages, tools));
            return toAssistantMessage(response, elapsedMs(start));
        } catch (OpenAIException e) {
            throw SdkSupport.translateOpenAiError(e);
        }
    }

    @Override
    public AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException {
        long start = System.nanoTime();
        Response[] completed = {null};
        boolean[] emitted = {false};
        IOException[] streamError = {null};
        try (StreamResponse<ResponseStreamEvent> stream =
                     client.responses().createStreaming(buildParams(messages, tools))) {
            stream.stream().forEach(event -> {
                if (streamError[0] != null) return;
                event.outputTextDelta().ifPresent(deltaEvent -> {
                    String delta = deltaEvent.delta().orElse("");
                    if (!delta.isEmpty()) {
                        emitted[0] = true;
                        onText.accept(delta);
                    }
                });
                event.completed().flatMap(ResponseCompletedEvent::response).ifPresent(resp -> completed[0] = resp);
                if (event.failed().isPresent()) {
                    streamError[0] = new IOException("Responses 流返回 response.failed");
                } else if (event.incomplete().isPresent()) {
                    streamError[0] = new IOException("Responses 流返回 response.incomplete");
                } else if (event.error().isPresent()) {
                    streamError[0] = new IOException("Responses 流返回 error 事件");
                }
            });
            if (streamError[0] != null) {
                throw streamError[0];
            }
            if (completed[0] == null) {
                throw new IOException("Responses 流在收到 response.completed 之前结束");
            }
            AssistantMessage reply = toAssistantMessage(completed[0], elapsedMs(start));
            if (!emitted[0] && !reply.message().isEmpty()) {
                onText.accept(reply.message());
            }
            return reply;
        } catch (OpenAIException e) {
            throw SdkSupport.translateOpenAiError(e);
        }
    }

    private ResponseCreateParams buildParams(List<Message> messages, List<AgentTool> tools) throws IOException {
        var params = ResponseCreateParams.builder()
                .model(model)
                .store(false)
                .addInclude(ResponseIncludable.REASONING_ENCRYPTED_CONTENT);

        List<String> instructions = new ArrayList<>();
        List<ResponseInputItem> items = new ArrayList<>();
        for (Message message : messages) {
            switch (message) {
                case SystemMessage(String text) -> instructions.add(text);
                case UserMessage(String text) -> items.add(ResponseInputItem.ofEasyInputMessage(
                        EasyInputMessage.builder().role(EasyInputMessage.Role.USER).content(text).build()));
                case AssistantMessage(String text, List<ToolCall> calls, Replay replay, Usage _, long _) -> {
                    if (replay instanceof ResponsesReplay(List<ResponseOutputItem> outputItems)) {
                        for (ResponseOutputItem item : outputItems) {
                            if (item.reasoning().isPresent()) {
                                items.add(ResponseInputItem.ofReasoning(item.reasoning().get()));
                            } else if (item.message().isPresent()) {
                                items.add(ResponseInputItem.ofResponseOutputMessage(item.message().get()));
                            } else if (item.functionCall().isPresent()) {
                                items.add(ResponseInputItem.ofFunctionCall(item.functionCall().get()));
                            }
                        }
                    } else {
                        if (!text.isEmpty()) {
                            items.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                                    .role(EasyInputMessage.Role.ASSISTANT).content(text).build()));
                        }
                        for (ToolCall call : calls) {
                            items.add(ResponseInputItem.ofFunctionCall(ResponseFunctionToolCall.builder()
                                    .callId(call.id())
                                    .name(call.name())
                                    .arguments(SdkSupport.JSON.writeValueAsString(call.input()))
                                    .build()));
                        }
                    }
                }
                case ToolResults(List<ToolResult> results) -> {
                    for (ToolResult result : results) {
                        items.add(ResponseInputItem.ofFunctionCallOutput(
                                ResponseInputItem.FunctionCallOutput.builder()
                                        .callId(result.toolUseId())
                                        .output(result.content())
                                        .build()));
                    }
                }
            }
        }
        if (!instructions.isEmpty()) {
            params.instructions(String.join("\n", instructions));
        }
        params.inputOfResponse(items);

        for (AgentTool tool : tools) {
            params.addTool(FunctionTool.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .parameters(toParameters(tool))
                    .strict(false)
                    .build());
        }
        return params.build();
    }

    private static FunctionTool.Parameters toParameters(AgentTool tool) {
        JsonNode schema = tool.rawInputSchema();
        if (schema == null || !schema.isObject()) {
            schema = io.github.x03b5.agent.dto.ToolSchema.emptyObjectNode();
        }
        var builder = FunctionTool.Parameters.builder();
        for (var entry : schema.properties()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.fromJsonNode(entry.getValue()));
        }
        return builder.build();
    }

    private static AssistantMessage toAssistantMessage(Response response, long durationMs) throws IOException {
        if (response.status().isPresent() && !ResponseStatus.COMPLETED.equals(response.status().get())) {
            throw new IOException("Responses 未完成，status=" + response.status().get());
        }
        var text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        List<ResponseOutputItem> outputItems = response.output().orElse(List.of());
        for (ResponseOutputItem item : outputItems) {
            if (item.message().isPresent()) {
                for (ResponseOutputMessage.Content part : item.message().get().content().orElse(List.of())) {
                    part.outputText().flatMap(ResponseOutputText::text).ifPresent(text::append);
                }
            } else if (item.functionCall().isPresent()) {
                ResponseFunctionToolCall fn = item.functionCall().get();
                calls.add(ToolCall.fromJson(
                        fn.callId().orElse(""), fn.name().orElse(""), fn.arguments().orElse(null)));
            }
        }
        Usage usage = response.usage().map(OpenAiResponsesClient::toUsage).orElse(Usage.ZERO);
        return new AssistantMessage(text.toString(), calls, new ResponsesReplay(List.copyOf(outputItems)),
                usage, durationMs);
    }

    private static Usage toUsage(ResponseUsage u) {
        long in = u.inputTokens().orElse(0L);
        long out = u.outputTokens().orElse(0L);
        long total = u.totalTokens().orElse(in + out);
        return new Usage(in, out, total);
    }

    static String normalizeBaseUrl(URI uri) {
        String text = uri.toString().replaceFirst("/+$", "");
        String path = uri.getPath();
        if (path == null || path.replace("/", "").isEmpty()) {
            return text + "/v1";
        }
        if (text.endsWith("/responses")) {
            text = text.substring(0, text.length() - "/responses".length()).replaceFirst("/+$", "");
        }
        return text;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private record ResponsesReplay(List<ResponseOutputItem> output) implements Replay {
    }
}
