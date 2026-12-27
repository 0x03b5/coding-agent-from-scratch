package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 使用 JDK 内置 {@link HttpClient} + Jackson 直接调用 Anthropic Messages API（非流式）。
 */
public final class AnthropicClient implements LlmClient {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_MAX_TOKENS = 2048;

    private final HttpClient http;
    private final URI endpoint;
    private final String apiKey;
    private final String model;

    public AnthropicClient(URI endpoint, String apiKey, String model) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint 不能为空");
        this.apiKey = apiKey;
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("请配置模型名称");
        }
        this.model = model;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public AssistantMessage chat(List<Message> messages, List<AgentTool> tools)
            throws IOException, InterruptedException {
        byte[] body = JSON.writeValueAsBytes(buildRequestBody(messages, tools));
        var reqBuilder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (apiKey != null && !apiKey.isBlank()) {
            reqBuilder.header("x-api-key", apiKey);
        }

        HttpResponse<String> response = http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Anthropic 请求失败，HTTP " + response.statusCode() + "：" + response.body());
        }
        return parseResponse(JSON.readTree(response.body()));
    }

    ObjectNode buildRequestBody(List<Message> messages, List<AgentTool> tools) {
        ObjectNode root = JSON.createObjectNode();
        root.put("model", model);
        root.put("max_tokens", DEFAULT_MAX_TOKENS);

        List<String> systems = new ArrayList<>();
        ArrayNode wireMessages = root.putArray("messages");
        for (Message message : messages) {
            switch (message) {
                case SystemMessage(String text) -> systems.add(text);
                case UserMessage(String text) -> {
                    ObjectNode user = wireMessages.addObject();
                    user.put("role", "user");
                    user.put("content", text);
                }
                case AssistantMessage(String text, List<ToolCall> calls) -> {
                    ObjectNode assistant = wireMessages.addObject();
                    assistant.put("role", "assistant");
                    ArrayNode content = assistant.putArray("content");
                    if (!text.isEmpty()) {
                        content.addObject().put("type", "text").put("text", text);
                    }
                    for (ToolCall call : calls) {
                        ObjectNode use = content.addObject();
                        use.put("type", "tool_use");
                        use.put("id", call.id());
                        use.put("name", call.name());
                        use.set("input", call.input());
                    }
                }
                case ToolResults(List<ToolResult> results) -> {
                    ObjectNode user = wireMessages.addObject();
                    user.put("role", "user");
                    ArrayNode content = user.putArray("content");
                    for (ToolResult result : results) {
                        ObjectNode item = content.addObject();
                        item.put("type", "tool_result");
                        item.put("tool_use_id", result.toolUseId());
                        item.put("content", result.content());
                        item.put("is_error", result.error());
                    }
                }
            }
        }
        if (!systems.isEmpty()) {
            root.put("system", String.join("\n", systems));
        }

        if (!tools.isEmpty()) {
            ArrayNode wireTools = root.putArray("tools");
            for (AgentTool tool : tools) {
                ObjectNode item = wireTools.addObject();
                item.put("name", tool.name());
                item.put("description", tool.description());
                item.set("input_schema", JSON.valueToTree(tool.inputSchema()));
            }
        }
        return root;
    }

    AssistantMessage parseResponse(JsonNode root) throws IOException {
        if (root == null || !root.isObject()) {
            throw new IOException("模型返回了无效的 JSON 响应");
        }
        String stopReason = root.path("stop_reason").asText("");
        var text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        JsonNode content = root.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                String type = block.path("type").asText("");
                switch (type) {
                    case "text" -> text.append(block.path("text").asText(""));
                    case "tool_use" -> {
                        String id = block.path("id").asText("");
                        String name = block.path("name").asText("");
                        JsonNode input = block.get("input");
                        if (id.isBlank() || name.isBlank() || input == null || !input.isObject()) {
                            throw new IOException("模型返回了不完整的 tool_use 块");
                        }
                        calls.add(new ToolCall(id, name, input));
                    }
                    default -> {
                        // 忽略其他非文本块
                    }
                }
            }
        }

        if (!calls.isEmpty()) {
            if (!"tool_use".equals(stopReason)) {
                throw new IOException("响应包含工具调用但 stop_reason 不是 tool_use：" + stopReason);
            }
        } else if (!"end_turn".equals(stopReason) && !"stop_sequence".equals(stopReason)) {
            throw new IOException("模型响应未正常结束，stop_reason=" + stopReason);
        }
        return new AssistantMessage(text.toString(), calls);
    }
}
