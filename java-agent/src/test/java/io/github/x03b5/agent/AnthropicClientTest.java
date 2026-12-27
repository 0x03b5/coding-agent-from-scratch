package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.tools.RuntimeVersionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sendsAssistantCallsAndMatchingResultsTogether() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            requests.add(JSON.readTree(exchange.getRequestBody()));
            String reply = requests.size() == 1 ? """
                    {"stop_reason":"tool_use","content":[
                      {"type":"text","text":"我来查询"},
                      {"type":"tool_use","id":"a","name":"runtime_version","input":{}},
                      {"type":"tool_use","id":"b","name":"unknown","input":{}}
                    ]}
                    """ : """
                    {"stop_reason":"end_turn","content":[{"type":"text","text":"完成"}]}
                    """;
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
            var agent = new Agent(new AnthropicClient(endpoint, "fake-key", "test-model"), List.of(new RuntimeVersionTool()));
            List<Message> history = agent.send("查版本");
            assertEquals(new Message.AssistantMessage("完成"), history.get(4));
            assertEquals(2, requests.size());
            assertEquals("runtime_version", requests.get(0).at("/tools/0/name").asText());
            assertTrue(requests.get(0).hasNonNull("system"));
            var messages = requests.get(1).get("messages");
            assertEquals(3, messages.size());
            assertEquals("查版本", messages.at("/0/content").asText());
            assertEquals("assistant", messages.at("/1/role").asText());
            assertEquals("a", messages.at("/1/content/1/id").asText());
            assertEquals("user", messages.at("/2/role").asText());
            assertEquals("a", messages.at("/2/content/0/tool_use_id").asText());
            assertEquals(Runtime.version().toString(), messages.at("/2/content/0/content").asText());
            assertEquals("b", messages.at("/2/content/1/tool_use_id").asText());
            assertTrue(messages.at("/2/content/1/is_error").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void incompleteResponseIsNotAFinalAnswer() throws Exception {
        var partial = HttpLlmClient.JSON.readValue("""
                {"stop_reason":"max_tokens","content":[{"type":"text","text":"未完成"}]}
                """, io.github.x03b5.agent.dto.AnthropicMessages.Response.class);
        var client = new AnthropicClient(URI.create("http://127.0.0.1/"), null, "test");
        assertThrows(IOException.class, () -> client.readReply(partial));
    }
}
