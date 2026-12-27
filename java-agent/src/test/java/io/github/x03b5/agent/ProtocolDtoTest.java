package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.dto.AnthropicMessages;
import io.github.x03b5.agent.dto.ChatCompletions;
import io.github.x03b5.agent.dto.Responses;
import io.github.x03b5.agent.dto.ToolSchema;
import io.github.x03b5.agent.tools.AgentTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.github.x03b5.agent.HttpLlmClient.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** 断言实际线上 JSON 的键名与值，避免只测试 Java 字段而漏掉注解错误。 */
class ProtocolDtoTest {
    private static final URI LOCAL = URI.create("http://127.0.0.1/");
    private final OpenAiChatClient chat = new OpenAiChatClient(LOCAL, null, "qwen");
    private final OpenAiResponsesClient responses = new OpenAiResponsesClient(LOCAL, null, "qwen");
    private final AnthropicClient anthropic = new AnthropicClient(LOCAL, null, "qwen");
    private final List<Message> prompt = List.of(new SystemMessage("指令"), new UserMessage("问题"));
    private final List<AgentTool> tools = List.of(new SampleEnumTool());

    @Test
    void eachProtocolUsesItsOwnSystemAndSchemaLocations() {
        JsonNode a = JSON.valueToTree(chat.buildRequest(prompt, tools, true));
        JsonNode b = JSON.valueToTree(responses.buildRequest(prompt, tools, false));
        JsonNode c = JSON.valueToTree(anthropic.buildRequest(prompt, tools, true));
        assertEquals("system", a.at("/messages/0/role").asText());
        assertEquals("指令", b.get("instructions").asText());
        assertEquals("指令", c.get("system").asText());
        assertEquals(2048, c.get("max_tokens").asInt());
        assertTrue(a.get("stream").asBoolean());
        assertFalse(b.get("stream").asBoolean());
        assertFalse(b.get("store").asBoolean());
        assertEquals("reasoning.encrypted_content", b.at("/include/0").asText());
        var schema = a.at("/tools/0/function/parameters");
        assertEquals(schema, b.at("/tools/0/parameters"));
        assertEquals(schema, c.at("/tools/0/input_schema"));
        assertFalse(schema.get("additionalProperties").asBoolean());
        assertEquals("beta", schema.at("/properties/mode/enum/1").asText());
    }

    @Test
    void omitsEmptyToolsAndIrrelevantFields() throws IOException {
        for (var client : List.of(chat, responses, anthropic)) {
            var request = client.buildRequest(prompt, List.of(), false);
            assertFalse(JSON.valueToTree(request).has("tools"));
        }
        JsonNode body = JSON.valueToTree(chat.buildRequest(prompt, List.of(), false));
        assertEquals(JSON.readTree("""
                {"role":"user","content":"问题"}
                """), body.at("/messages/1"));
    }

    @Test
    void chatReplaysReasoningAndStringArgumentsWithToolCallId() throws IOException {
        var response = JSON.readValue("""
                {"vendor_field":true,"choices":[{"finish_reason":"tool_calls","message":{
                  "role":"assistant","content":null,"reasoning_content":"opaque",
                  "tool_calls":[{"type":"function","id":"c1","function":{"name":"f","arguments":"{}"}}]}}]}
                """, ChatCompletions.Response.class);
        var answer = chat.readReply(response);
        var result = new ToolResults(List.of(new ToolResult("c1", "ok", false)));
        JsonNode body = JSON.valueToTree(chat.buildRequest(List.of(answer, result), tools, false));
        assertEquals("opaque", body.at("/messages/0/reasoning_content").asText());
        assertEquals("{}", body.at("/messages/0/tool_calls/0/function/arguments").textValue());
        assertEquals("c1", body.at("/messages/1/tool_call_id").asText());
        assertEquals("", answer.message());
    }

    @Test
    void responsesPreservesEncryptedItemOrderAndUsesCallId() throws IOException {
        var response = JSON.readValue("""
                {"status":"completed","output":[
                  {"type":"reasoning","id":"rs1","encrypted_content":"opaque","summary":[]},
                  {"type":"function_call","id":"item","call_id":"c1","name":"f","arguments":"{}"}]}
                """, Responses.Response.class);
        var answer = responses.readReply(response);
        var result = new ToolResults(List.of(new ToolResult(answer.toolCalls().get(0).id(), "ok", false)));
        JsonNode body = JSON.valueToTree(responses.buildRequest(List.of(answer, result), tools, true));
        assertEquals("opaque", body.at("/input/0/encrypted_content").asText());
        assertEquals("function_call", body.at("/input/1/type").asText());
        assertEquals("item", body.at("/input/1/id").asText());
        assertEquals("c1", body.at("/input/2/call_id").asText());
    }

    @Test
    void anthropicReplaysSignedBlocksAndStructuredToolInput() throws IOException {
        var response = JSON.readValue("""
                {"stop_reason":"tool_use","content":[
                  {"type":"thinking","thinking":"sample","signature":"sig"},
                  {"type":"redacted_thinking","data":"opaque"},
                  {"type":"text","text":"可见"},
                  {"type":"tool_use","name":"f","id":"c1","input":{}}]}
                """, AnthropicMessages.Response.class);
        var answer = anthropic.readReply(response);
        var result = new ToolResults(List.of(new ToolResult("c1", "失败", true)));
        JsonNode body = JSON.valueToTree(anthropic.buildRequest(List.of(answer, result), tools, true));
        assertEquals("可见", answer.message());
        assertEquals("thinking", body.at("/messages/0/content/0/type").asText());
        assertEquals("sig", body.at("/messages/0/content/0/signature").asText());
        assertEquals("opaque", body.at("/messages/0/content/1/data").asText());
        assertTrue(body.at("/messages/0/content/3/input").isObject());
        assertEquals("c1", body.at("/messages/1/content/0/tool_use_id").asText());
        assertTrue(body.at("/messages/1/content/0/is_error").asBoolean());
    }

    private static final class SampleEnumTool implements AgentTool {
        @Override
        public String name() {
            return "sample";
        }

        @Override
        public String description() {
            return "用于校验 ToolSchema 序列化";
        }

        @Override
        public ToolSchema inputSchema() {
            var mode = new ToolSchema.Property("string", "模式", List.of("alpha", "beta"));
            return new ToolSchema("object", Map.of("mode", mode), List.of("mode"), false);
        }

        @Override
        public String execute(JsonNode input) {
            return "ok";
        }
    }
}
