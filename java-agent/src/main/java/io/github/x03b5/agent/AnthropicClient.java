package io.github.x03b5.agent;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.*;
import com.fasterxml.jackson.databind.JsonNode;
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
 * 基于官方 {@code com.anthropic:anthropic-java} SDK 的 Messages API 客户端。
 */
public final class AnthropicClient implements LlmClient {
    private static final long DEFAULT_MAX_TOKENS = 4096L;
    private final com.anthropic.client.AnthropicClient client;
    private final String model;

    public AnthropicClient(URI baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, SdkSupport.DEFAULT_TIMEOUT, SdkSupport.DEFAULT_MAX_RETRIES);
    }

    public AnthropicClient(URI baseUrl, String apiKey, String model, Duration timeout, int maxRetries) {
        Objects.requireNonNull(baseUrl, "baseUrl 不能为空");
        this.model = SdkSupport.requireModel(model);
        this.client = AnthropicOkHttpClient.builder()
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
            com.anthropic.models.messages.Message response = client.messages().create(buildParams(messages, tools));
            return toAssistantMessage(response, elapsedMs(start));
        } catch (AnthropicException e) {
            throw SdkSupport.translateAnthropicError(e);
        }
    }

    @Override
    public AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException {
        long start = System.nanoTime();
        var accumulator = MessageAccumulator.create();
        try (StreamResponse<RawMessageStreamEvent> stream =
                     client.messages().createStreaming(buildParams(messages, tools))) {
            stream.stream().forEach(event -> {
                accumulator.accumulate(event);
                event.contentBlockDelta()
                        .flatMap(delta -> delta.delta().text())
                        .map(TextDelta::text)
                        .filter(s -> !s.isEmpty())
                        .ifPresent(onText);
            });
            return toAssistantMessage(accumulator.message(), elapsedMs(start));
        } catch (AnthropicException e) {
            throw SdkSupport.translateAnthropicError(e);
        } catch (IllegalStateException e) {
            throw new IOException("Anthropic 流式响应未正常结束：" + e.getMessage(), e);
        }
    }

    private MessageCreateParams buildParams(List<Message> messages, List<AgentTool> tools) {
        var params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(DEFAULT_MAX_TOKENS);

        List<String> systems = new ArrayList<>();
        for (Message message : messages) {
            switch (message) {
                case SystemMessage(String text) -> systems.add(text);
                case UserMessage(String text) -> params.addUserMessage(text);
                case AssistantMessage(String text, List<ToolCall> calls, Replay replay, Usage _, long _) -> {
                    if (replay instanceof AnthropicReplay(com.anthropic.models.messages.Message raw)) {
                        params.addMessage(raw);
                    } else {
                        List<ContentBlockParam> blocks = new ArrayList<>();
                        if (!text.isEmpty()) {
                            blocks.add(ContentBlockParam.ofText(text));
                        }
                        for (ToolCall call : calls) {
                            blocks.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                                    .id(call.id())
                                    .name(call.name())
                                    .input(JsonValue.fromJsonNode(call.input()))
                                    .build()));
                        }
                        params.addAssistantMessageOfContentBlockParams(blocks);
                    }
                }
                case ToolResults(List<ToolResult> results) -> {
                    List<ContentBlockParam> blocks = new ArrayList<>();
                    for (ToolResult result : results) {
                        blocks.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                                .toolUseId(result.toolUseId())
                                .content(result.content())
                                .isError(result.error())
                                .build()));
                    }
                    params.addUserMessageOfContentBlockParams(blocks);
                }
            }
        }
        if (!systems.isEmpty()) {
            params.system(String.join("\n", systems));
        }

        for (AgentTool tool : tools) {
            params.addTool(toAnthropicTool(tool));
        }
        return params.build();
    }

    private static Tool toAnthropicTool(AgentTool tool) {
        JsonNode schema = tool.rawInputSchema();
        if (schema == null || !schema.isObject()) {
            schema = io.github.x03b5.agent.dto.ToolSchema.emptyObjectNode();
        }
        var propsBuilder = Tool.InputSchema.Properties.builder();
        JsonNode propertiesNode = schema.get("properties");
        if (propertiesNode != null && propertiesNode.isObject()) {
            for (var entry : propertiesNode.properties()) {
                propsBuilder.putAdditionalProperty(entry.getKey(), JsonValue.fromJsonNode(entry.getValue()));
            }
        }
        var inputSchemaBuilder = Tool.InputSchema.builder()
                .properties(propsBuilder.build());
        JsonNode requiredNode = schema.get("required");
        if (requiredNode != null && requiredNode.isArray()) {
            List<String> required = new ArrayList<>();
            for (JsonNode item : requiredNode) {
                if (item.isTextual()) {
                    required.add(item.asText());
                }
            }
            inputSchemaBuilder.required(required);
        }
        for (var entry : schema.properties()) {
            String key = entry.getKey();
            if (!"type".equals(key) && !"properties".equals(key) && !"required".equals(key)) {
                inputSchemaBuilder.putAdditionalProperty(key, JsonValue.fromJsonNode(entry.getValue()));
            }
        }
        return Tool.builder()
                .name(tool.name())
                .description(tool.description())
                .inputSchema(inputSchemaBuilder.build())
                .build();
    }

    private static AssistantMessage toAssistantMessage(
            com.anthropic.models.messages.Message response, long durationMs) throws IOException {
        if (response.stopReason().isPresent() && StopReason.MAX_TOKENS.equals(response.stopReason().get())) {
            throw new IOException("Anthropic 回复因 max_tokens 被截断");
        }
        var text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        for (ContentBlock block : response.content()) {
            if (block.isText()) {
                text.append(block.asText().text());
            } else if (block.isToolUse()) {
                ToolUseBlock use = block.asToolUse();
                JsonNode input = use._input().convert(JsonNode.class);
                if (input == null || input.isNull()) {
                    input = SdkSupport.JSON.createObjectNode();
                }
                calls.add(ToolCall.from(use.id(), use.name(), input));
            }
        }
        com.anthropic.models.messages.Usage u = response.usage();
        Usage usage = u == null ? Usage.ZERO : Usage.of(u.inputTokens(), u.outputTokens());
        return new AssistantMessage(text.toString(), calls, new AnthropicReplay(response), usage, durationMs);
    }

    /**
     * Anthropic Java SDK 会在 baseUrl 之后自动拼接 /v1/messages，因此这里兼容传入完整地址或仅基地址。
     */
    static String normalizeBaseUrl(URI uri) {
        String text = uri.toString().replaceFirst("/+$", "");
        if (text.endsWith("/v1/messages")) {
            text = text.substring(0, text.length() - "/v1/messages".length()).replaceFirst("/+$", "");
        } else if (text.endsWith("/v1")) {
            text = text.substring(0, text.length() - "/v1".length()).replaceFirst("/+$", "");
        }
        return text;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private record AnthropicReplay(com.anthropic.models.messages.Message raw) implements Replay {
    }
}
